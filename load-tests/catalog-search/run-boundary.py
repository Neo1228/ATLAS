"""Local #1335 runner. No external endpoints; one fresh, owner-labelled project per cell."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener
import hashlib
import json
import math
import os
import re
import secrets
import shutil
import signal
import socket
import subprocess as sp
import sys
import threading
import time

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE.parent / 'lib'))
import atlas_local  # noqa: E402

QUERIES = ['atlas broad catalog item', 'atlas broad catalog', 'atlas needle',
           'running shoes', '운동화', 'backpack', 'coffee maker', 'dog food']
BASE = '5d9d63ac27686c341274003c651ff2b2214ff9a0'
TAG = 'sale1335-' + secrets.token_hex(6)
OUT = Path(os.environ['LOAD_OUT']).resolve()
LOCK = Path(os.environ['ATLAS_MEASURE_LOCK'])
PAIRS = int(os.getenv('SALE_PAIRS', '3'))
RATE = int(os.getenv('LOAD_RATE', '30'))
DURATION = os.getenv('LOAD_DURATION', '180s')
VUS = int(os.getenv('SEARCH_VUS', '24'))
PCT = int(os.getenv('SALE_FILTER_PCT', '30'))
WARM_SECONDS = int(os.getenv('SALE_WARM_SECONDS', '120'))
# Heartbeats prove liveness; they do not renew the helper's absolute expiry.
LEASE_MINUTES = 60 + math.ceil(6 * PAIRS * (WARM_SECONDS + 300) / 60)
PORTS = ['ATLAS_GLOBAL_DB_PORT', 'ATLAS_GLOBAL_REDIS_PORT', 'ATLAS_GLOBAL_APP_A_PORT',
         'ATLAS_GLOBAL_EDGE_PORT', 'SALE_EDGE_PORT', 'SALE_METRICS_A', 'SALE_METRICS_B']
SALT = secrets.token_hex(16)
STOP = threading.Event()
LOST = threading.Event()
LOCAL = {'http_proxy': '', 'https_proxy': '', 'HTTP_PROXY': '', 'HTTPS_PROXY': '',
         'NO_PROXY': 'localhost,127.0.0.1', 'no_proxy': 'localhost,127.0.0.1'}


def command(*args, stdin=None, env=None, cwd=ROOT, timeout=900, log=None):
    result = sp.run(args, input=stdin, cwd=cwd, text=True, timeout=timeout, check=True,
                    env=env, stdout=log if log else sp.PIPE, stderr=sp.STDOUT if log else None)
    return (result.stdout or '').strip()


def save(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + '\n')


def now():
    return time.time_ns() // 1_000_000


def until(ms):
    while ms > now():
        if LOST.is_set():
            raise RuntimeError('lost exclusive measurement lease')
        time.sleep(min(0.2, max(0.001, (ms - now()) / 1000)))


def lock(action):
    # The host helper's default acquire/release may prune unrelated Docker volumes.
    env = os.environ.copy()
    if action == 'guard':
        env.pop('ATLAS_MEASURE_NO_DOCKER', None)
    else:
        env['ATLAS_MEASURE_NO_DOCKER'] = '1'
    env['ATLAS_MEASURE_OWNER_PID'] = str(os.getpid())
    if action == 'acquire':
        command(str(LOCK), action, TAG, str(LEASE_MINUTES), env=env, timeout=900)
    else:
        command(str(LOCK), action, TAG, env=env, timeout=30)


def check_host():
    if LOST.is_set():
        raise RuntimeError('measurement ownership lost')
    if command('docker', 'info', '--format', '{{.ID}}') != DAEMON:
        raise RuntimeError('Docker daemon changed')
    lock('guard')
    for row in command('docker', 'ps', '--format', '{{.ID}}|{{.Label "atlasexp"}}').splitlines():
        if row.split('|')[-1] != TAG:
            raise RuntimeError('unrelated or unlabelled workload; abort without touching it')


def renew():
    while not STOP.wait(30):
        try:
            lock('heartbeat')
            check_host()
        except Exception:
            LOST.set()
            return


def prepare_image(revision, role):
    source = OUT / 'source' / role
    source.mkdir(parents=True)
    (source.parent / '.sale-archive').touch()
    # Keep the trace-only source tree outside all worktrees' tracked source directories.
    archive = source.parent / (role + '.tar')
    modules = [p for p in command('git', 'ls-tree', '-d', '--name-only', revision).splitlines()
               if re.fullmatch(r'Atlas-[a-z-]+', p)]
    if 'Atlas-application' not in modules or 'Atlas-catalog' not in modules:
        raise RuntimeError('missing ATLAS modules in revision')
    command('git', 'archive', '--format=tar', '--output=' + str(archive), revision, '--',
            *modules, 'gradle', 'gradlew', 'gradle.properties', 'build.gradle', 'settings.gradle', 'config')
    command('tar', '-xf', str(archive), '-C', str(source))
    command(sys.executable, str(HERE / 'trace-fixture.py'), str(source))
    env = os.environ.copy()
    if 'JDK25_HOME' in env:
        env['JAVA_HOME'] = env['JDK25_HOME']
    image = 'atlas-sale-local:' + TAG + '-' + role
    with (OUT / (role + '-build.log')).open('w') as log:
        command('./gradlew', '--no-daemon', ':Atlas-application:bootJar', cwd=source, env=env, log=log)
        app = source / 'Atlas-application'
        jars = [j for j in (app / 'build/libs').glob('*.jar') if not j.name.endswith('-plain.jar')]
        if len(jars) != 1:
            raise RuntimeError('ambiguous bootJar')
        target = app / 'build/libs/Atlas-application.jar'
        if jars[0] != target:
            shutil.copyfile(jars[0], target)
        check_host()
        command('docker', 'build', '--label', 'atlasexp=' + TAG, '--label', 'atlas.commit=' + revision,
                '-t', image, str(app), log=log)
    return image


def environment(arm, image):
    env = {**os.environ, **LOCAL, 'SALE_IMAGE': image, 'SALE_TAG': TAG, 'SALE_TRACE_SALT': SALT,
           'ATLAS_DB_POOL_MAX': '20', 'ATLAS_LOAD_SHEDDING_ENABLED': 'false',
           'ATLAS_CATALOG_CACHE_ENABLED': 'false' if arm == 'O' else 'true',
           'ATLAS_CATALOG_CACHE_TTL': 'PT30S',
           'SALE_PROFILES': 'observability,sale-freshness' if arm == 'B' else 'observability'}
    with ExitStack() as stack:
        for name in PORTS:
            sock = stack.enter_context(socket.socket())
            sock.bind(('127.0.0.1', 0))
            env[name] = str(sock.getsockname()[1])
    return env


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def fetch(url, headers=None, timeout=32):
    if not re.match(r'^http://127[.]0[.]0[.]1:[0-9]+/', url):
        raise RuntimeError('only the disposable local stack is allowed')
    try:
        local = build_opener(ProxyHandler({}), NoRedirect())
        with local.open(Request(url, headers=headers or {}), timeout=timeout) as res:
            return res.status, res.headers, res.read().decode('utf-8')
    except HTTPError as ex:
        return ex.code, ex.headers, ''
    except (URLError, TimeoutError, ConnectionError):
        return 0, {}, ''


class Cell:
    def __init__(self, arm, route, pair, image, kind='load'):
        self.arm, self.route, self.pair = arm, route, pair
        self.run = f'{pair:02d}-{arm}-{route}-{kind}'
        self.folder = OUT / self.run
        self.folder.mkdir()
        self.env = environment(arm, image)
        self.project = TAG + '-' + self.run.lower()
        self.address = 'http://127.0.0.1:' + self.env['SALE_EDGE_PORT' if route == 'edge' else 'ATLAS_GLOBAL_EDGE_PORT']
        self.meta = dict(run=self.run, arm=arm, route=route, pair=pair, kind=kind,
                         project=self.project, filter=PCT, rate=RATE, vus=VUS, duration=DURATION, warm=WARM_SECONDS,
                         offered=RATE * int(DURATION[:-1]), seed=1335, image=image)

    def compose(self, *args, **kwargs):
        return command('docker', 'compose', '--env-file', '/dev/null', '-p', self.project,
                       '--project-directory', str(ROOT), '-f', 'load-tests/compose-global-load-shedding.yaml',
                       '-f', 'load-tests/compose-sale-boundary.yaml', *args, env=self.env, **kwargs)

    def sql(self, sql, *params):
        return self.compose('exec', '-T', 'postgres', 'psql', '-XqAt', '-U', 'atlas', '-d', 'atlas',
                            '-v', 'ON_ERROR_STOP=1', *params, stdin=sql)

    def clock(self):
        records = []
        for _ in range(4):
            start = now()
            db = int(self.sql('select floor(extract(epoch from clock_timestamp()) * 1000)::bigint;'))
            records.append([db - now(), db - start])
        return records

    def prepare(self):
        for port in ['SALE_METRICS_A', 'SALE_METRICS_B']:
            url = 'http://127.0.0.1:' + self.env[port] + '/actuator/health/readiness'
            for _ in range(120):
                if fetch(url, timeout=2)[0] == 200:
                    break
                time.sleep(1)
            else:
                raise RuntimeError('app is not ready: ' + port)
        self.sql('CREATE EXTENSION IF NOT EXISTS pg_stat_statements;')
        count = self.sql((HERE.parent / 'seed-catalog-read.sql').read_text(),
                         '-v', 'sellers=200', '-v', 'products_per_seller=500')
        if count.splitlines()[-1] != '200|100000|200000|100000':
            raise RuntimeError('unexpected seed: ' + count)
        self.meta['seed_counts'] = count
        self.meta['clock_before'] = self.clock()

    def window(self, start, end):
        digest = self.sql((HERE / 'sale-boundary.sql').read_text(), '-v', 'start_ms=' + str(start),
                          '-v', 'end_ms=' + str(end)).splitlines()[-1]
        if self.meta.setdefault('digest', digest) != digest or not re.fullmatch('[a-f0-9]{32}', digest):
            raise RuntimeError('fixture data drift within cell')
        self.meta.update(sale_start=start, sale_end=end)

    def read(self, q, filtered, seq, slow=False):
        params = {'q': QUERIES[q], 'limit': 5}
        if filtered:
            params['maxPriceWon'] = 10000
        url = self.address + '/api/products/search?' + urlencode(params).replace('+', '%20')
        headers = {'Cache-Control': 'no-cache'} if self.arm == 'O' else {}
        if slow:
            headers['X-Atlas-Probe'] = 'slow'
        start = now()
        status, response, body = fetch(url, headers)
        end = now()
        items = None
        if status == 200:
            items = [[item['product']['productId'], [[v['skuId'], v['effectivePriceWon']]
                      for v in item['variants']]] for item in json.loads(body)['items']]
        return dict(run=self.run, arm=self.arm, route=self.route, seq=seq, queryIndex=q, min=None,
                    max=10000 if filtered else None, start=start, end=end, duration=end-start,
                    status=status, id=response.get('X-Request-ID'), layer=response.get('X-Cache-Status', 'origin'),
                    policy=response.get('Cache-Control', ''), items=items, slow=slow)

    def oracle(self):
        expected = {}
        for phase, bounds in [('before', (7200, 10800)), ('during', (-3600, 3600)), ('after', (-7200, -3600))]:
            mark = now()
            self.window(mark + bounds[0] * 1000, mark + bounds[1] * 1000)
            for q in range(8):
                for filtered in (False, True):
                    item = self.read(q, filtered, 0)
                    if item['status'] != 200:
                        raise RuntimeError('incomplete uncached oracle: ' + phase)
                    expected[f'{phase}:{q}:{int(filtered)}'] = item['items']
        def ids(phase, filtered):
            return [x[0] for x in expected[f'{phase}:2:{filtered}']]

        if (ids('before', 1) == ids('during', 1) or ids('before', 0) != ids('during', 0)
                or expected['before:2:0'] == expected['during:2:0']
                or any(expected[f'before:2:{f}'] != expected[f'after:2:{f}'] for f in (0, 1))):
            raise RuntimeError('missing needle membership or price boundary in oracle')
        save(OUT / 'oracle.json', {'digest': self.meta['digest'], 'items': expected})

    def snapshot(self, suffix):
        for app in ['A', 'B']:
            url = 'http://127.0.0.1:' + self.env['SALE_METRICS_' + app] + '/actuator/prometheus'
            status, _, content = fetch(url)
            if status != 200:
                raise RuntimeError('missing observability scrape')
            lines = [line for line in content.splitlines()
                     if line.startswith(('atlas_catalog_read_cache_', 'hikaricp_', 'jvm_gc_', 'process_cpu_'))]
            (self.folder / f'{app}-{suffix}.prom').write_text('\n'.join(lines) + '\n')
        stats = self.sql("""SELECT queryid, calls, total_exec_time, rows, shared_blks_hit, shared_blks_read,
                 CASE WHEN query ILIKE '%catalog_search_grams%' THEN 'rank' ELSE 'sku' END
                 FROM pg_stat_statements WHERE (query ILIKE '%catalog_search_grams%' OR query ILIKE '%seller_sku%')
                 AND query NOT ILIKE '%pg_stat_statements%' ORDER BY queryid;""")
        (self.folder / f'statements-{suffix}.txt').write_text(stats + '\n')
        ids = self.compose('ps', '-q').splitlines()
        if not ids:
            raise RuntimeError('lost local measurement stack')
        (self.folder / f'cpu-{suffix}.txt').write_text(command(
            'docker', 'stats', '--no-stream', '--format', '{{.Name}} {{.CPUPerc}} {{.MemUsage}}', *ids) + '\n')

    def load(self):
        # Install the actual boundaries BEFORE warming. Never rewrite a warmed sale window.
        mark = now()
        t0 = mark + WARM_SECONDS * 1000
        self.window(t0 + 45000, t0 + 105000)
        self.meta['target_start'] = t0
        warm = []
        for repeat in range(4):
            until(mark + repeat * WARM_SECONDS * 250)
            for filtered in (False, True):
                for q in range(8):
                    row = self.read(q, filtered, len(warm))
                    warm.append(row)
                    if row['status'] != 200:
                        raise RuntimeError('warm-up request did not complete: ' + str(row['status']))
        save(self.folder / 'warm.json', warm)
        if self.arm == 'A' and self.route == 'edge' and not any(x['layer'] == 'HIT' for x in warm):
            # The full-key rotation can outlast 1 s. Verify immediate repeat on a known positive key.
            self.read(2, True, 0)
            confirm = self.read(2, True, 1)
            save(self.folder / 'edge-proof.json', confirm)
            if confirm['layer'] != 'HIT':
                raise RuntimeError('A lacks the edge-cache positive control')
        check_host()
        self.snapshot('before')
        if now() >= t0:
            raise RuntimeError('warm-up exceeded budget: increase SALE_WARM_SECONDS for ALL paired arms')
        env = {**self.env, 'BASE_URL': self.address, 'ARM': self.arm, 'ROUTE': self.route,
               'QUERIES_JSON': json.dumps(QUERIES), 'LOAD_DURATION': DURATION, 'LOAD_RATE': str(RATE),
               'SALE_FILTER_PCT': str(PCT), 'SEARCH_VUS': str(VUS), 'RUN_ID': self.run,
               'SUMMARY_PATH': str(self.folder / 'k6.json')}
        until(t0)
        with (self.folder / 'k6.log').open('w') as log:
            process = sp.Popen(['k6', 'run', '--quiet', '--log-format', 'raw', '--console-output',
                                str(self.folder / 'requests.jsonl'), str(HERE / 'sale-boundary.js')],
                               env=env, stdout=log, stderr=sp.STDOUT)
            try:
                deadline = time.monotonic() + int(DURATION[:-1]) + 60
                while process.poll() is None:
                    if LOST.is_set() or time.monotonic() >= deadline:
                        raise RuntimeError('load interrupted; preserve incomplete cell')
                    time.sleep(0.5)
                if process.returncode:
                    raise RuntimeError('k6 failed; inspect k6.log')
            finally:
                if process.poll() is None:
                    process.terminate()
                    process.wait(timeout=10)
        self.snapshot('after')

    def probe(self):
        # Standalone low-rate edge test. A cold response is deliberately returned after S.
        start = now() + 5000
        self.window(start, start + 60000)
        rows = []
        with ThreadPoolExecutor(max_workers=32) as pool:
            for boundary in (start, start + 60000):
                # No shared-key flush: a new test generation only inside this cell.
                self.compose('exec', '-T', 'redis', 'redis-cli', 'INCR', 'catalog:search:version')
                for delta in range(-1000, 2501, 100):
                    # Offset the 100 ms sampling grid: exact equality is covered by the fixed clock test.
                    until(boundary + delta + 25)
                    # Keep the filtered key cold until the delayed request.
                    rows.append(pool.submit(self.read, 2, delta >= -300, len(rows), delta == -300))
        with (self.folder / 'requests.jsonl').open('w') as log:
            for future in rows:
                print(json.dumps(future.result()), file=log)

    def traces(self):
        with (self.folder / 'trace.jsonl').open('w') as out:
            for app in ('app-a', 'app-b'):
                content = self.compose('logs', '--no-color', '--no-log-prefix', app)
                for line in content.splitlines():
                    if line.startswith('SALE1335 '):
                        record = json.loads(line.removeprefix('SALE1335 '))
                        print(json.dumps(dict(record, node=app)), file=out)

    def owned(self):
        if command('docker', 'info', '--format', '{{.ID}}') != DAEMON:
            raise RuntimeError('Docker daemon changed; skip teardown')
        rows = command('docker', 'ps', '-a', '--filter', 'label=com.docker.compose.project=' + self.project,
                       '--format', '{{.ID}}|{{.Label "atlasexp"}}').splitlines()
        if any(row.split('|')[-1] != TAG for row in rows):
            raise RuntimeError('ownership mismatch; skip teardown')
        return rows

    def execute(self):
        check_host()
        if self.owned():
            raise RuntimeError('project collision; refuse reuse')
        save(self.folder / 'meta.json', self.meta)
        try:
            self.compose('up', '-d', '--no-build', 'postgres', 'redis', 'mailpit', 'app-a', 'app-b', 'nginx', 'edge')
            check_host()
            self.prepare()
            if self.meta['kind'] == 'oracle':
                self.oracle()
            elif self.meta['kind'] == 'probe':
                self.probe()
            else:
                self.load()
            self.meta['clock_after'] = self.clock()
            self.traces()
            check_host()
            self.meta['complete'] = True
        finally:
            save(self.folder / 'meta.json', self.meta)
            # Never run a global prune, never stop an unlabelled or different project.
            if self.owned():
                self.compose('down', '--volumes', '--timeout', '30')


@contextmanager
def exclusive():
    lock('acquire')
    heartbeat = threading.Thread(target=renew, daemon=True)
    try:
        check_host()
        heartbeat.start()
        yield
    finally:
        STOP.set()
        if heartbeat.ident is not None:
            heartbeat.join(timeout=60)
        # heartbeat verifies the token even when a failed stack remains for inspection.
        lock('heartbeat')
        lock('release')


def valid_output(output):
    root = Path(atlas_local.path('out', 'issue-1335')).resolve()
    path = output.resolve()
    return path != root and path.is_relative_to(root) and not path.exists()


def run():
    global DAEMON
    if not LOCK.is_absolute() or not os.access(LOCK, os.X_OK):
        raise SystemExit('set ATLAS_MEASURE_LOCK to the audited absolute host lock helper')
    helper = LOCK.read_text()
    if 'ATLAS_MEASURE_NO_DOCKER' not in helper or 'ATLAS_MEASURE_OWNER_PID' not in helper:
        raise SystemExit('measurement lock must support no-prune acquire/release and owner PID')
    if not valid_output(OUT):
        raise SystemExit('use a NEW load directory under ATLAS_LOCAL/out/issue-1335/')
    if os.getenv('SALE_ARMS', 'O,A,B') != 'O,A,B' or os.getenv('SALE_SEED', '1335') != '1335':
        raise SystemExit('fixed seed and arms required')
    if not 30 <= WARM_SECONDS <= 600:
        raise SystemExit('SALE_WARM_SECONDS must be 30..600 for all paired arms')
    if PCT not in (0, 30, 100) or PAIRS < 3 or RATE != 30 or DURATION != '180s' or VUS != 24:
        raise SystemExit('registered design: 30/s x 180s, 24 VU, >=3 pairs, filter=0,30,100')
    if os.getenv('SALE_BASE_REF', BASE) != BASE or command('git', 'status', '--porcelain'):
        raise SystemExit('pin the reviewed baseline and commit the candidate before measuring')
    revision = command('git', 'rev-parse', 'HEAD')
    command('git', 'merge-base', '--is-ancestor', BASE, revision)
    os.environ.update(LOCAL)
    endpoint = os.getenv('DOCKER_HOST') or command('docker', 'context', 'inspect', '--format',
                                                   '{{.Endpoints.docker.Host}}')
    # The existing helper explicitly targets a Colima socket; also pin that same daemon in this process.
    helper_socket = re.search(r'^export DOCKER_HOST=(unix://[^\s]+)$', helper, re.MULTILINE)
    if not helper_socket or not endpoint.startswith('unix://') or endpoint != helper_socket[1]:
        raise SystemExit('use the same local Colima socket as the measurement lock helper')
    os.environ.pop('DOCKER_CONTEXT', None)
    os.environ['DOCKER_HOST'] = endpoint
    DAEMON = command('docker', 'info', '--format', '{{.ID}}')
    if not DAEMON or not shutil.which('k6') or not shutil.which('tar'):
        raise SystemExit('Docker daemon, tar and k6 CLI required')
    command('docker', 'ps')
    OUT.mkdir(parents=True)
    save(OUT / 'design.json', dict(base=BASE, candidate=revision, filter=PCT, pairs=PAIRS, seed=1335,
                                   rate=RATE, duration=DURATION, vus=VUS, tag=TAG, warm=WARM_SECONDS, lease_minutes=LEASE_MINUTES,
                                   k6=command('k6', 'version'), compose=command('docker', 'compose', 'version'),
                                   fixture_sha256=hashlib.sha256((HERE / 'sale-boundary.sql').read_bytes()).hexdigest()))
    with exclusive():
        images = {}
        try:
            images['A'] = prepare_image(BASE, 'baseline')
            images['B'] = prepare_image(revision, 'candidate')
            images['O'] = images['A']
            Cell('O', 'origin', 0, images['O'], 'oracle').execute()
            for route in ('origin', 'edge'):
                for arm in ('O', 'A', 'B'):
                    Cell(arm, route, 0, images[arm], 'probe').execute()
                for pair in range(1, PAIRS + 1):
                    for arm in ('OAB' if pair % 2 else 'OBA'):
                        Cell(arm, route, pair, images[arm]).execute()
        finally:
            if command('docker', 'info', '--format', '{{.ID}}') == DAEMON:
                for image in set(images.values()):
                    if command('docker', 'image', 'inspect', '--format', '{{index .Config.Labels "atlasexp"}}',
                               image) == TAG:
                        command('docker', 'image', 'rm', image)


if __name__ == '__main__':
    def terminate(signum, _frame):
        raise SystemExit(128 + signum)

    signal.signal(signal.SIGTERM, terminate)
    run()
