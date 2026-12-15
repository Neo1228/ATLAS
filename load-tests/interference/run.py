#!/usr/bin/env python3
"""EXP-183 간섭 측정 구동기(호스트 쪽, 표준 라이브러리만 사용).

한 앱 JVM에서 보호 대상 흐름(buyer-checkout.js의 checkout 세션)에 후보 경로(상품 검색)의 부하가 얼마나 번지는지 잰다.
구성(config)마다 앱을 새로 만들고, 구성 안의 팔은 무작위 순서로 돌린다. 반복(rep)마다 구성 순서도 섞는다.

  run.py up        스택 기동(postgres, redis, app-a, prometheus, grafana), 100k product 시드
  run.py run       --reps 3 --seed 183
  run.py summary   results 폴더 집계(Markdown)
  run.py down      컨테이너와 볼륨 삭제

결과는 저장소 밖($ATLAS_LOCAL/cache/interference)에 둔다. 비밀 없음(로컬 합성 데이터).
"""
import os as _os
import sys as _sys
_sys.path.insert(0, _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), '../lib'))
import atlas_local  # noqa: E402
import argparse
import collections
import json
import os
import random
import re
import statistics
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, '..', '..'))
CACHE = os.environ.get('INTERFERENCE_CACHE') or atlas_local.path('cache', 'interference')
RESULTS = os.path.join(CACHE, 'results')
PROJECT = 'atlas-exp183'
PORTS = {'ATLAS_GLOBAL_DB_PORT': '55483', 'ATLAS_GLOBAL_REDIS_PORT': '56483', 'ATLAS_GLOBAL_APP_A_PORT': '18083',
         'ATLAS_GLOBAL_PROM_PORT': '19083', 'ATLAS_GLOBAL_GRAFANA_PORT': '13083', 'ATLAS_DB_POOL_MAX': '10', 'EXP183_MAIL_PORT': '18283'}
BASE_URL = 'http://127.0.0.1:' + PORTS['ATLAS_GLOBAL_APP_A_PORT']
ASPROF = os.environ.get('ASPROF_DIR', os.path.join(os.path.expanduser('~/Documents/ATLAS'), '.local/tools/async-profiler-4.0-linux-arm64'))
QUERIES = '["atlas broad catalog item","atlas broad catalog","atlas needle","running shoes","운동화","backpack","coffee maker","dog food"]'
COMPOSE = ['docker', 'compose', '-p', PROJECT, '--project-directory', ROOT,
           '-f', os.path.join(ROOT, 'load-tests/compose-global-load-shedding.yaml'), '-f', os.path.join(HERE, 'compose.overlay.yaml')]
# 구성: 앱 환경 변수와 그 구성에서 도는 팔
CONFIGS = {
    'default': ({'ATLAS_LOAD_SHEDDING_ENABLED': 'true', 'ATLAS_CATALOG_CACHE_ENABLED': 'false'}, ['A0', 'A1']),
    'nosched': ({'ATLAS_LOAD_SHEDDING_ENABLED': 'false', 'ATLAS_CATALOG_CACHE_ENABLED': 'false'}, ['A0x', 'A1x']),
    'recommended': ({'ATLAS_LOAD_SHEDDING_ENABLED': 'true', 'ATLAS_CATALOG_CACHE_ENABLED': 'true'}, ['A0c', 'A2']),
}
STRESSED = {'A1', 'A1x', 'A2'}
SEARCH_RATE = 30
CHECKOUT_DURATION = 60
STRESS_DURATION = 100


K6_PASSWORD = 'Pw-' + os.urandom(12).hex()      # 실행마다 새로 만든 합성 계정 비밀번호, 출력하지 않음


def env(extra=None):
    e = dict(os.environ, **PORTS, K6_TEST_ACCOUNT_PASSWORD=K6_PASSWORD, K6_MAIL_API_URL='http://127.0.0.1:' + PORTS['EXP183_MAIL_PORT'])
    e.update(extra or {})
    return e


def sh(cmd, extra=None, check=True, **kw):
    r = subprocess.run(cmd, capture_output=True, text=True, env=env(extra), **kw)
    if check and r.returncode:
        sys.exit(f'{cmd[:5]} failed: {r.stderr[-400:]}')
    return r.stdout.strip()


def dc(*args, extra=None, check=True):
    return sh([*COMPOSE, *args], extra, check)


def wait_ready():
    for _ in range(180):
        r = subprocess.run(['curl', '-fsS', '-o', '/dev/null', '--max-time', '3', BASE_URL + '/api/products?limit=1'])
        if r.returncode == 0:
            return
        time.sleep(2)
    sys.exit('app not ready')


def cmd_up(args):
    jar = os.path.join(ROOT, 'Atlas-application/build/libs/Atlas-application.jar')
    if not os.path.exists(jar):
        sys.exit('bootJar 없음: ./gradlew :Atlas-application:bootJar')
    sh(['docker', 'build', '-q', '-t', 'atlas-application:exp183', os.path.join(ROOT, 'Atlas-application')])
    dc('up', '-d', '--no-build', '--wait', 'postgres', 'redis', 'mailpit')
    dc('up', '-d', '--no-build', 'app-a', extra=CONFIGS['default'][0])
    wait_ready()
    seed = subprocess.run([*COMPOSE, 'exec', '-T', 'postgres', 'psql', '-XAt', '-v', 'ON_ERROR_STOP=1', '-U', 'atlas', '-d', 'atlas',
                           '-v', 'sellers=200', '-v', 'products_per_seller=500'],
                          stdin=open(os.path.join(ROOT, 'load-tests/seed-catalog-read.sql')), capture_output=True, text=True, env=env())
    if seed.returncode:
        sys.exit(seed.stderr[-400:])
    print('seed', seed.stdout.strip().split('\n')[-1])
    dc('exec', '-T', 'postgres', 'psql', '-XAt', '-U', 'atlas', '-d', 'atlas', '-c',
       'VACUUM ANALYZE product, product_channel_availability, seller_sku, product_listing_projection')
    dc('up', '-d', '--no-build', 'prometheus', 'grafana', 'grafana-image-renderer')


def cmd_down(args):
    dc('down', '-v', '--remove-orphans')


def pct_ms(v):
    return None if v is None else round(v, 1)


def recreate_app(cfg):
    dc('up', '-d', '--no-build', '--force-recreate', 'app-a', extra=CONFIGS[cfg][0])
    wait_ready()
    time.sleep(3)


def checkout_k6(run_id, duration, summary_file, warm=False):
    cmd = ['k6', 'run', '--quiet', '-e', f'BASE_URL={BASE_URL}', '-e', f'RUN_ID={run_id}',
           '-e', 'UNIT_PRICE_WON=1000', '-e', f'DURATION={duration}s', '-e', 'FIXED_VUS=6',
           '-e', 'SESSION_RATE_NUMERATOR=278', '-e', 'SESSION_RATE_TIME_UNIT=100s', '-e', f'SUMMARY_FILE={summary_file}',
           os.path.join(HERE, 'checkout-session.js')]
    return cmd


def stress_k6(arm, duration):
    return ['k6', 'run', '--quiet', '-e', f'BASE_URL={BASE_URL}', '-e', f'ARM={arm}', '-e', f'RATE={SEARCH_RATE}',
            '-e', f'DURATION={duration}s', '-e', f'QUERIES_JSON={QUERIES}', '-e', 'SEARCH_VUS=8',
            os.path.join(ROOT, 'load-tests/catalog-search/mix.js')]


def warm_search():
    for _ in range(4):
        for q in json.loads(QUERIES):
            subprocess.run(['curl', '-fsS', '-G', '--data-urlencode', f'q={q}', '--data-urlencode', 'limit=5',
                            BASE_URL + '/api/products/search', '-o', '/dev/null', '--max-time', '30'], check=False)


def docker_stat(names):
    out = sh(['docker', 'stats', '--no-stream', '--format', '{{.Name}} {{.CPUPerc}}'], check=False)
    return {line.split()[0]: line.split()[1] for line in out.split('\n') if line and any(n in line.split()[0] for n in names)}


def attribute(collapsed_path):
    """collapsed stack의 가장 깊은 com.atlas.<module> 프레임으로 표본을 귀속한다."""
    total = 0
    by = collections.Counter()
    for line in open(collapsed_path, encoding='utf-8', errors='replace'):
        stack, _, n = line.rstrip('\n').rpartition(' ')
        if not n.isdigit():
            continue
        n = int(n)
        total += n
        frames = stack.split(';')
        module = None
        for f in reversed(frames):
            m = re.match(r'com/atlas/([a-z]+)/', f)
            if m:
                module = m.group(1)
                break
        by[module or ('(jdk/spring)' if frames else '(none)')] += n
    return total, dict(by)


def run_arm(rep, cfg, arm, idx, args):
    name = f'{idx:02d}-r{rep}-{cfg}-{arm}'
    path = os.path.join(RESULTS, name + '.json')
    if os.path.exists(path):
        return
    os.makedirs(RESULTS, exist_ok=True)
    for _ in range(60):
        vm = float(sh(['colima', 'ssh', '--', 'cat', '/proc/loadavg']).split()[0])
        if vm < args.vm_gate and os.getloadavg()[0] < args.host_gate:
            break
        time.sleep(5)
    pre = {'vm_load1': vm, 'host_load1': os.getloadavg()[0]}
    run_id = f'e{rep}{arm}{int(time.time()) % 100000}'
    summary_file = os.path.join(CACHE, f'{name}.checkout.json')
    stress = None
    t0 = time.time()
    if arm in STRESSED:
        stress = subprocess.Popen(stress_k6(arm, STRESS_DURATION), stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=env())
    checkout = subprocess.Popen(checkout_k6(run_id, CHECKOUT_DURATION, summary_file), stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=env())
    prof = None
    # 측정 창(setup 뒤)에 맞춰 15초 뒤에 40초 CPU 표본. 장비가 없으면 건너뛴다.
    if args.profile and arm in ('A0', 'A1', 'A0c', 'A2'):
        time.sleep(18)
        app = f'{PROJECT}-app-a-1'
        subprocess.run(['docker', 'exec', app, 'rm', '-rf', '/tmp/ap.collapsed'], capture_output=True)
        sh(['docker', 'exec', app, 'sh', '-c', 'test -x /tmp/async-profiler/bin/asprof'], check=False)
        prof = subprocess.Popen(['docker', 'exec', app, '/tmp/async-profiler/bin/asprof', '-d', '40', '-e', 'itimer', '-o', 'collapsed',
                                 '-f', '/tmp/ap.collapsed', '1'], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    stats = {}
    time.sleep(max(0, 40 - (time.time() - t0)))
    stats = docker_stat([f'{PROJECT}-app-a', f'{PROJECT}-postgres', f'{PROJECT}-redis'])
    out_c = checkout.communicate()[0]
    out_s = stress.communicate()[0] if stress else ''
    cpu = None
    if prof:
        prof.communicate()
        local = os.path.join(CACHE, f'{name}.collapsed')
        subprocess.run(['docker', 'cp', f'{PROJECT}-app-a-1:/tmp/ap.collapsed', local], capture_output=True)
        if os.path.exists(local):
            total, by = attribute(local)
            cpu = {'samples': total, 'by_module': by}
    try:
        summary = json.load(open(summary_file))
    except (OSError, ValueError):
        summary = {'error': out_c[-300:]}
    if not summary.get('completedCheckoutSessions'):
        summary['void_k6_tail'] = out_c[-400:]   # 세션 0건 run의 원인을 남긴다(2026-12-10 run 7/18에서 원인 미확인)
    search = None
    for line in out_s.split('\n'):
        if line.startswith('RESULT '):
            search = json.loads(line[7:])
    post = {'vm_load1': float(sh(['colima', 'ssh', '--', 'cat', '/proc/loadavg']).split()[0]), 'host_load1': os.getloadavg()[0]}
    result = dict(name=name, rep=rep, config=cfg, arm=arm, idx=idx, start_epoch=t0, end_epoch=time.time(), checkout=summary, search=search, cpu_profile=cpu,
                  docker_stats=stats, pre=pre, post=post,
                  contaminated=pre['vm_load1'] >= args.vm_gate or pre['host_load1'] >= args.host_gate)
    json.dump(result, open(path, 'w'))
    c = summary.get('checkoutSessionLatencyMs') or {}
    print(name, 'p50', pct_ms(c.get('p50')), 'p95', pct_ms(c.get('p95')), 'p99', pct_ms(c.get('p99')),
          'err', summary.get('checkoutSessionErrors'), 'drop', summary.get('droppedIterations'),
          'done', summary.get('completedCheckoutSessions'), 'search', (search or {}).get('search'), flush=True)


def cmd_run(args):
    rng = random.Random(args.seed)
    if args.profile:
        app = f'{PROJECT}-app-a-1'
    idx = 0
    for rep in range(1, args.reps + 1):
        cfgs = list(CONFIGS)
        rng.shuffle(cfgs)
        for cfg in cfgs:
            if args.arms and not (set(CONFIGS[cfg][1]) & set(args.arms)):
                continue          # 선택한 팔이 없는 구성은 앱 재생성도 건너뛴다(재캡처 run용)
            recreate_app(cfg)
            if args.profile:
                sh(['docker', 'cp', ASPROF, f'{PROJECT}-app-a-1:/tmp/async-profiler'])
                sh(['docker', 'exec', f'{PROJECT}-app-a-1', 'chmod', '-R', '+x', '/tmp/async-profiler/bin'], check=False)
            warm_search()
            # 워밍업: 측정 제외 checkout 20초
            subprocess.run(checkout_k6(f'w{rep}{cfg[:3]}{int(time.time()) % 100000}', 20, os.path.join(CACHE, 'warm.json')),
                           capture_output=True, env=env())
            arms = [a for a in CONFIGS[cfg][1] if not args.arms or a in args.arms]
            rng.shuffle(arms)
            for arm in arms:
                idx += 1
                run_arm(rep, cfg, arm, idx, args)


def load_results():
    return [json.load(open(os.path.join(RESULTS, f))) for f in sorted(os.listdir(RESULTS)) if f.endswith('.json')]


def cmd_summary(args):
    runs = load_results()
    by = collections.defaultdict(list)
    for r in runs:
        by[r['arm']].append(r)

    def lat(r, key):
        return (r['checkout'].get('checkoutSessionLatencyMs') or {}).get(key)
    print('| 팔 | 구성 | run 수(오염) | checkout p50 ms(run별) | p95 ms(run별) | p99 ms(run별) | 오류 | dropped | 완료 | 검색 p95 ms | 검색 오류율 |')
    print('|---|---|---|---|---|---|---|---|---|---|---|')
    for arm in ['A0', 'A1', 'A0x', 'A1x', 'A0c', 'A2']:
        rs = sorted(by.get(arm, []), key=lambda r: r['rep'])
        if not rs:
            continue
        f = lambda key: '/'.join(str(round(lat(r, key), 1)) if lat(r, key) is not None else '-' for r in rs)
        sp = '/'.join(str((r['search'] or {}).get('search', {}).get('p95', '-')) for r in rs) if arm in STRESSED else '-'
        se = '/'.join(str((r['search'] or {}).get('search', {}).get('err_rate', '-')) for r in rs) if arm in STRESSED else '-'
        print(f"| {arm} | {rs[0]['config']} | {len(rs)}({sum(r['contaminated'] for r in rs)}) | {f('p50')} | {f('p95')} | {f('p99')} | "
              f"{'/'.join(str(r['checkout'].get('checkoutSessionErrors')) for r in rs)} | "
              f"{'/'.join(str(r['checkout'].get('droppedIterations')) for r in rs)} | "
              f"{'/'.join(str(r['checkout'].get('completedCheckoutSessions')) for r in rs)} | {sp} | {se} |")
    print('\n쌍 비교(같은 rep 안의 기준선 대비, m2.2 기준: p95 비 ≥ 1.30 그리고 차 ≥ 20 ms, 또는 오류·drop ≥ +0.1%p)\n')
    print('| 쌍 | rep별 p95 비 | rep별 p95 차 ms | 중앙값 비 | 중앙값 차 ms | 오류+drop 증가(rep별) | m2.2 판정 |')
    print('|---|---|---|---|---|---|---|')
    for base, arm, label in [('A0', 'A1', '기본 구성 (i)'), ('A0x', 'A1x', '무보호 참조'), ('A0c', 'A2', '권장 구성 (ii)')]:
        b = {r['rep']: r for r in by.get(base, [])}
        a = {r['rep']: r for r in by.get(arm, [])}
        reps = sorted(set(a) & set(b))
        ratios, diffs, rate_up = [], [], []
        for rep in reps:
            pb, pa = lat(b[rep], 'p95'), lat(a[rep], 'p95')
            if pb and pa:
                ratios.append(pa / pb)
                diffs.append(pa - pb)
            def bad(r):
                planned = r['checkout'].get('plannedSessions') or 1
                return 100.0 * ((r['checkout'].get('checkoutSessionErrors') or 0) + (r['checkout'].get('droppedIterations') or 0)) / planned
            rate_up.append(round(bad(a[rep]) - bad(b[rep]), 2))
        if not ratios:
            continue
        mr, md = statistics.median(ratios), statistics.median(diffs)
        verdict = 'PASS(간섭 있음)' if (mr >= 1.30 and md >= 20) or statistics.median(rate_up) >= 0.1 else 'FAIL(간섭 기준 미달)'
        print(f"| {label} {base}→{arm} | {'/'.join(f'{x:.2f}' for x in ratios)} | {'/'.join(f'{x:.1f}' for x in diffs)} | {mr:.2f} | {md:.1f} | "
              f"{'/'.join(str(x) for x in rate_up)} | {verdict} |")
    print('\nCPU 표본 귀속(async-profiler itimer, 모듈은 가장 깊은 com.atlas 프레임)\n')
    print('| 팔 | run | 표본 수 | 모듈별 점유(%) |')
    print('|---|---|---|---|')
    for r in runs:
        c = r.get('cpu_profile')
        if c and c['samples']:
            share = ', '.join(f"{m} {100*n/c['samples']:.1f}" for m, n in sorted(c['by_module'].items(), key=lambda kv: -kv[1])[:6])
            print(f"| {r['arm']} | r{r['rep']} | {c['samples']} | {share} |")


def main():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest='cmd', required=True)
    sub.add_parser('up').set_defaults(fn=cmd_up)
    sub.add_parser('down').set_defaults(fn=cmd_down)
    sub.add_parser('summary').set_defaults(fn=cmd_summary)
    run = sub.add_parser('run')
    run.add_argument('--reps', type=int, default=3)
    run.add_argument('--seed', type=int, default=183)
    run.add_argument('--vm-gate', type=float, default=4.0)
    run.add_argument('--host-gate', type=float, default=12.0)
    run.add_argument('--profile', action='store_true')
    run.add_argument('--arms', default='', help='쉼표로 고른 팔만 실행(GUI 재캡처용, 생략하면 구성의 모든 팔)')
    run.set_defaults(fn=cmd_run)
    args = parser.parse_args()
    args.arms = [a for a in getattr(args, 'arms', '').split(',') if a]
    args.fn(args)


if __name__ == '__main__':
    main()
