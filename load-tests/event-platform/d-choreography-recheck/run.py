#!/usr/bin/env python3
"""EXP-192 시나리오 D 구동기(호스트 쪽, 표준 라이브러리만 사용). EXP-183 saga 하네스를 분산 환경에서 다시 측정한다.

  run.py up [--evidence]     이미지 빌드, Kafka 3 broker + PostgreSQL 5개 + 서비스 컨테이너 기동, 스키마 생성
  run.py run [--patterns a,c,d,c0,d0] [--scenarios ...] [--reps 3] [--seed 192]
                             행렬을 무작위 순서로 실행. 결과는 run별 JSON(재개 가능)
  run.py summary             결과 JSON을 Markdown 표로 집계
  run.py down                컨테이너와 볼륨 삭제

패턴: a DB 오케스트레이션(기준), c choreography(partition key = orderId), d outbox+inbox,
      c0, d0 = 같은 패턴에서 partition key 만 메시지마다 임의 값(key 가설의 대조군)
시나리오: base, burst(300/s 60 s), X3, X6, X7, X7r, X9, X8b(broker 1대 kill), X11(rebalance 중 kill)

결과와 run 산출물은 저장소 밖(~/.cache/atlas-ev-d192)에 둔다. 서비스 컨테이너는 saga-patterns/saga.py 를 그대로 쓰며
(EXP-183 하네스, JVM 아님) 컨테이너 PID 1(entry.py)이 run 폴더의 env.json 에 맞춰 role 을 띄운다.
"""
import argparse
import collections
import importlib.util
import json
import os
import random
import re
import shutil
import statistics
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
LOAD_TESTS = os.path.abspath(os.path.join(HERE, '..', '..'))
CACHE = os.path.expanduser(os.environ.get('EV_D_CACHE', '~/.cache/atlas-ev-d192'))
OUT_DIR = os.path.join(CACHE, 'out')
CONF_DIR = os.path.join(CACHE, 'conf')
RESULTS = os.path.join(CACHE, os.environ.get('EV_D_RESULTS', 'results'))
TAG = os.environ.get('EV_D_TAG', 'd192')
PROJECT = f'atlas-ev-{TAG}'
IMAGE = 'atlas-saga-harness:dist'
ENV = dict(os.environ, EV_TAG=TAG, EV_OUT_DIR=OUT_DIR, EV_CONF_DIR=CONF_DIR)
KAFKA_BROKERS = ('kafka-1', 'kafka-2', 'kafka-3')

spec = importlib.util.spec_from_file_location('saga_base', os.path.join(LOAD_TESTS, 'saga-patterns', 'run.py'))
base = importlib.util.module_from_spec(spec)
spec.loader.exec_module(base)      # analyze, pct, scenario_env 를 그대로 재사용(EXP-183과 같은 판정 규칙)

ALL = {
    'a': ['base', 'burst', 'X3', 'X9'],
    'c': ['base', 'burst', 'X3', 'X6', 'X7', 'X7r', 'X9', 'X8b', 'X11'],
    'd': ['base', 'burst', 'X3', 'X6', 'X7', 'X7r', 'X9', 'X8b', 'X11'],
    'c0': ['base', 'X6', 'X7', 'X7r'],
    'd0': ['base', 'X6', 'X7', 'X7r'],
}
DEADLINE_S = 120


def compose_cmd(evidence=False):
    cmd = ['docker', 'compose', '-p', PROJECT, '-f', os.path.join(LOAD_TESTS, 'event-platform', 'compose.kafka.yaml'),
           '-f', os.path.join(HERE, 'compose.saga.yaml')]
    return cmd + (['--profile', 'evidence'] if evidence else [])


def sh(*args, check=True, **kw):
    r = subprocess.run(args, capture_output=True, text=True, env=ENV, **kw)
    if check and r.returncode:
        raise RuntimeError(f'{args}: {r.stderr.strip() or r.stdout.strip()}')
    return r.stdout.strip()


def cname(service):
    return f'{PROJECT}-{service}-1'


def dx(service, *args, env=None):
    cmd = ['docker', 'exec']
    for k, v in (env or {}).items():
        cmd += ['-e', f'{k}={v}']
    return sh(*cmd, cname(service), *args)


def admin(mode, env=None):
    return dx('svc-orch', 'python', '/harness/saga.py', mode, env=env)


def vm_load1():
    return float(dx('svc-orch', 'cat', '/proc/loadavg').split()[0])


GATE = os.path.join(LOAD_TESTS, 'event-platform', 'run-gate.sh')


def run_gate(*args):
    """run-gate.sh(pre|warmup|start)를 부른다. (종료코드, 출력). 규칙의 정본은 그 스크립트다."""
    r = subprocess.run(['bash', GATE, *args], capture_output=True, text=True, env=ENV)
    return r.returncode, (r.stdout + r.stderr).strip()


def skew():
    samples = []
    for _ in range(5):
        before = time.time()
        vm = float(dx('svc-orch', 'python', '-c', 'import time;print(time.time())'))
        after = time.time()
        samples.append(vm - (before + after) / 2)
    return statistics.median(samples)


def scenario_env(pattern, scenario):
    """EXP-183 의 scenario_env 에 EXP-192 변형을 얹는다. 패턴 이름의 0 접미사는 partition key 를 임의 값으로 바꾼다."""
    letter = pattern[0]
    env = dict(KEY_MODE='rand' if pattern.endswith('0') else 'saga')
    if scenario == 'X3':
        env.update(CRASH_ROLE='payment', CRASH_POINT='X3')
    elif scenario == 'X6':
        env['DUP'] = '1'
    elif scenario == 'X7':
        env['STALE'] = '1'
    elif scenario == 'X7r':
        env.update(STALE='1', STALE_ALL='1', STALE_DELAY_S='0', STALE_JITTER_S='1.5')
    return env, letter


def lock_holder_is_me(tag):
    """측정 잠금 보유자가 이 tag 인지. 보유자가 바뀐 구간의 run 은 폐기 대상이라 run 시작 전에 확인한다."""
    root = os.path.abspath(os.path.join(HERE, '..', '..', '..'))
    first = sh('bash', os.path.join(root, '.omp', 'scripts', 'measure-lock.sh'), 'status', check=False).split('\n')[0]
    return first.startswith(f'held by {tag} ')


def run_one(idx, pattern, scenario, rep, args, clock_skew):
    name = f'{idx:03d}-{pattern}-{scenario}-{rep}'
    result_path = os.path.join(RESULTS, name + '.json')
    if os.path.exists(result_path):
        return
    run_dir = f'run-{idx}'
    host_out = os.path.join(OUT_DIR, run_dir)
    shutil.rmtree(host_out, ignore_errors=True)
    os.makedirs(host_out)
    # 시작 게이트(#1255 교정): 호스트·VM load1 은 기록만 하고, guard 종료코드 0 과 스택 유휴 CPU 합 < VM CPU 25% 일 때 CLEAN(정본은 ../run-gate.sh).
    gate_rc, gate_line = run_gate('start', TAG, name, args.lock_tag or TAG, str(int(args.gate_wait)))
    print(gate_line.splitlines()[0] if gate_line else f'{name}: gate rc {gate_rc}', flush=True)
    if gate_rc == 7:
        raise SystemExit(f'{name}: lock holder is not {args.lock_tag or TAG}; stop (measure-lock.sh acquire first)')
    gate_ok = gate_rc == 0
    pre = {'vm_load1': vm_load1(), 'host_load1': os.getloadavg()[0], 'gate': gate_line.splitlines()[0] if gate_line else ''}
    if args.strict_gate and not gate_ok:
        print(f'{name}: gate not met; skipped, no result file', flush=True)
        return False
    admin('reset')
    rate, duration = (300.0, 60.0) if scenario == 'burst' else (args.rate, args.duration)
    sce_env, letter = scenario_env(pattern, scenario)
    env = {'PATTERN': letter, 'RUN': f'r{idx}', 'OUT': f'/out/{run_dir}', 'RATE': str(rate), 'DURATION': str(duration),
           'CRASH_AT_S': str(args.crash_at), 'RESTART_DELAY_S': '2', **sce_env}
    if args.trace:
        env['OTLP_URL'] = 'jaeger:4318'
    with open(os.path.join(host_out, 'env.json'), 'w') as handle:
        json.dump(env, handle)
    admin('topics', env=env)                       # RF 3, partition 12 topic 을 서비스 기동 전에 만든다
    with open(os.path.join(OUT_DIR, 'current'), 'w') as handle:
        handle.write(f'/out/{run_dir}')
    time.sleep(args.settle)                        # 서비스 기동, consumer group 안정화(두 instance, partition 12)
    start_host = time.time()
    start_vm = start_host + clock_skew
    with open(os.path.join(host_out, 'start_ts'), 'w') as handle:
        handle.write(repr(start_vm))
    inject_vm = None
    extra = {}
    if scenario in ('X8b', 'X9', 'X11'):
        time.sleep(max(0, start_host + args.crash_at - time.time()))
        inject_vm = time.time() + clock_skew
        if scenario == 'X9':
            sh('docker', 'pause', cname('pg-orch'))
            time.sleep(10)
            sh('docker', 'unpause', cname('pg-orch'))
        elif scenario == 'X8b':
            sh('docker', 'kill', cname('kafka-1'))        # broker 1대 SIGKILL, 20 s 뒤 재기동
            time.sleep(20)
            sh('docker', 'start', cname('kafka-1'))
            wait_brokers()
        else:
            # X11: payment instance 1 kill -> 3 s 뒤 재기동(JoinGroup 으로 rebalance 시작) -> 0.5 s 뒤 instance 2 kill(rebalance 중)
            sh('docker', 'kill', cname('svc-payment-1'))
            time.sleep(3)
            sh('docker', 'start', cname('svc-payment-1'))
            time.sleep(0.5)
            extra['rebalance_kill_ts'] = time.time() + clock_skew
            sh('docker', 'kill', cname('svc-payment-2'))
            time.sleep(4)
            sh('docker', 'start', cname('svc-payment-2'))
    offered_file = os.path.join(host_out, 'offered')
    for _ in range(int(duration * 10) + 900):
        if os.path.exists(offered_file) and open(offered_file).read().strip():
            break
        time.sleep(0.1)
    offered = int(open(offered_file).read())
    t_offered = time.time()
    state = {}
    deadline = max(args.deadline, 180 if scenario == 'burst' else 0)
    while time.time() - t_offered < deadline:
        state = json.loads(admin('pending'))
        if state['total'] >= offered and state['pending'] == 0:
            break
        time.sleep(1)
    data = json.loads(admin('collect', env={'OUT': f'/out/{run_dir}'}))
    drain_s = None                                  # stuck 이 영구인지 느린 수렴인지 구분: 수렴 대기 만료 뒤 최대 120 s 더 기다려 비종료 0이 되는 시각
    if state.get('pending', 0) > 0 or state.get('total', 0) < offered:
        t_drain = time.time()
        while time.time() - t_drain < 120:
            state = json.loads(admin('pending'))
            if state['total'] >= offered and state['pending'] == 0:
                drain_s = time.time() - t_offered
                break
            time.sleep(2)
    open(os.path.join(host_out, 'stop'), 'w').close()
    post = {'vm_load1': vm_load1(), 'host_load1': os.getloadavg()[0]}
    throttle = run_gate('end', TAG, name)[1].splitlines()[0] if gate_ok else ''
    kill_file = os.path.join(host_out, 'kill_ts')
    kill_vm = float(open(kill_file).read()) if os.path.exists(kill_file) and open(kill_file).read().strip() else None
    result = base.analyze(pattern, scenario, offered, data, kill_vm, inject_vm, start_vm)
    result.update(extend(data), drain_s=drain_s, **extra)
    if args.evidence and (kill_vm or inject_vm):
        admin('evidence', env={'PATTERN': pattern, 'SCENARIO': scenario, 'KILL_TS': repr(kill_vm or inject_vm),
                               'START_TS': repr(start_vm), **({'OTLP_URL': 'jaeger:4318'} if args.trace else {})})
    if not args.keep_topics:
        admin('cleanup', env=env)
    result.update(name=name, idx=idx, pattern=pattern, scenario=scenario, rep=rep, pre=pre, post=post, throttle=throttle,
                  contaminated=not gate_ok,
                  rate=rate, duration=duration, run_ts=start_host)
    os.makedirs(RESULTS, exist_ok=True)
    with open(result_path, 'w') as handle:
        json.dump(result, handle)
    print(name, json.dumps({k: result.get(k) for k in ('stuck', 'inconsistent', 'dup_sagas', 'dup_excess', 'comp_bad',
                                                       'stock_leak', 'conv_p50', 'conv_p95')}), flush=True)


def wait_brokers():
    """kill 한 broker 가 healthy 로 돌아오고 ISR 에 합류할 시간을 준다. 다음 run 의 RF 3 topic 생성이 3 broker 를 요구한다."""
    for _ in range(90):
        states = [sh('docker', 'inspect', '-f', '{{.State.Health.Status}}', cname(b), check=False) for b in KAFKA_BROKERS]
        if all(s == 'healthy' for s in states):
            break
        time.sleep(2)
    time.sleep(10)


def extend(data):
    """EXP-183 의 analyze 에 없는 보상·재고 불변식. COMPENSATED saga 의 순 효과 0, 재고 누수 = 예약 - 해제 - COMPLETED 수."""
    sagas, effects = data['sagas'], data['effects']
    compensated = [s for s in sagas if s[1] == 'COMPENSATED']
    completed = [s for s in sagas if s[1] == 'COMPLETED']
    comp_bad = 0
    for saga, *_ in compensated:
        e = effects.get(saga, {})
        if not (e.get('reserve', 0) - e.get('release', 0) == 0 and e.get('capture', 0) == 0
                and e.get('ledger', 0) == 0 and e.get('notify', 0) == 0):
            comp_bad += 1
    stock_delta = (data.get('stock_start', 0) - data['stock']) if data.get('stock') is not None else None
    return {'compensated': len(compensated), 'completed_state': len(completed), 'comp_bad': comp_bad,
            'stock_leak': (stock_delta - len(completed)) if stock_delta is not None else None}


def cmd_up(args):
    # (가) 스택 기동 전: 호스트 load1 기준선(8 미만)과 guard. 통과하지 못하면 스택을 올리지 않는다.
    rc, out = run_gate('pre', args.lock_tag or TAG)
    print(out, flush=True)
    if rc:
        raise SystemExit(rc)
    sh('docker', 'build', '-q', '-t', IMAGE, '-f', os.path.join(HERE, 'Dockerfile'), LOAD_TESTS)
    os.makedirs(OUT_DIR, exist_ok=True)
    os.makedirs(CONF_DIR, exist_ok=True)
    # Colima 는 $HOME 만 VM 과 공유하므로 Grafana 설정을 캐시(홈 아래)로 복사해 bind mount 한다.
    shutil.rmtree(os.path.join(CONF_DIR, 'grafana'), ignore_errors=True)
    if os.path.isdir(os.path.join(HERE, 'grafana')):
        shutil.copytree(os.path.join(HERE, 'grafana'), os.path.join(CONF_DIR, 'grafana'))
    shutil.copy(os.path.join(HERE, 'prometheus.yml'), os.path.join(CONF_DIR, 'prometheus.yml'))
    subprocess.run([*compose_cmd(args.evidence), 'up', '-d', '--wait'], check=True, env=ENV)
    print(admin('init'))
    print('다음 단계: (나) 부하 워밍업은 `run.py warmup`(부하 윈도 반복, 첫 윈도 폐기, 3 윈도 안정). 부하 없는 sleep 대기는 쓰지 않는다', flush=True)


def cmd_warmup(args):
    """(나) 부하 워밍업: (d) base 를 윈도로 반복(결과는 results-warmup 에 따로 둔다). 첫 윈도는 폐기하고 이어진 3 윈도의 지연 p95 가 안정일 때까지.
    서비스는 Python 이라 JIT 워밍업은 없고 PostgreSQL shared_buffers, Kafka page cache, topic 메타데이터, 연결 풀이 대상이다. 안정 판정은 run-gate.sh settle-check."""
    global RESULTS
    RESULTS = RESULTS + '-warmup'
    shutil.rmtree(RESULTS, ignore_errors=True)
    clock_skew = skew()
    args.strict_gate = True
    values = []
    for window in range(1, args.max_windows + 1):
        run_one(9000 + window, 'd', 'base', window, args, clock_skew)
        path = os.path.join(RESULTS, f'{9000 + window:03d}-d-base-{window}.json')
        if not os.path.exists(path):
            print(f'warmup window {window}: 게이트 미통과로 결과 0건', flush=True)
            continue
        value = json.load(open(path))['lat_p95']
        print(f'WARMUP window={window} lat_p95={value}', flush=True)
        if window > 1 and value is not None:
            values.append(value)
        if len(values) >= 3:
            rc, out = run_gate('settle-check', *[str(v) for v in values])
            print(out, flush=True)
            if rc == 0:
                return
    raise SystemExit('UNSTABLE: 최대 윈도 안에 안정 판정 0건')


def cmd_evidence_load(args):
    """results JSON(오염 run 포함 전체)를 evidence_result 표에 적재한다. Grafana 막대 패널의 입력."""
    admin('init')
    cols = ('stuck', 'inconsistent', 'dup_sagas', 'dup_excess', 'conv_p50', 'conv_p95', 'lat_p50', 'lat_p95',
            'msg_per_saga', 'bytes_per_saga', 'stmt_per_saga')
    rows = []
    for f in sorted(os.listdir(RESULTS)):
        if f.endswith('.json'):
            r = json.load(open(os.path.join(RESULTS, f)))
            vals = ['NULL' if r[c] is None else repr(float(r[c])) for c in cols]
            rows.append(f"('{r['name']}','{r['pattern']}','{r['scenario']}',{r['rep']},{','.join(vals)})")
    sql = 'TRUNCATE evidence_result; INSERT INTO evidence_result VALUES ' + ','.join(rows) + ';'
    sh('docker', 'exec', cname('pg-orch'), 'psql', '-q', '-U', 'saga', '-d', 'orch', '-c', sql)
    print(f'evidence_result: {len(rows)} rows')


def cmd_down(args):
    subprocess.run([*compose_cmd(True), 'down', '-v', '--remove-orphans'], check=True, env=ENV)


def cmd_run(args):
    patterns = args.patterns.split(',')
    matrix = []
    for p in patterns:
        for s in (args.scenarios.split(',') if args.scenarios else ALL[p]):
            if s in ALL[p]:
                matrix += [(p, s, rep) for rep in range(1, args.reps + 1)]
    random.Random(args.seed).shuffle(matrix)
    clock_skew = skew()
    print(f'matrix {len(matrix)} runs, seed {args.seed}, clock skew {clock_skew:.3f}s', flush=True)
    started = time.time()
    for idx, (p, s, rep) in enumerate(matrix, args.idx_base + 1):
        if args.budget_min and time.time() - started > args.budget_min * 60:
            print('budget reached; resume with the same arguments', flush=True)
            return
        if args.lock_tag and not lock_holder_is_me(args.lock_tag):
            print(f'lock holder is not {args.lock_tag}; stop before run {idx}', flush=True)
            return
        run_one(idx, p, s, rep, args, clock_skew)


def fmt(v, digits=2):
    return '-' if v is None else (f'{v:.{digits}f}' if isinstance(v, float) else str(v))


def cmd_summary(args):
    runs = [json.load(open(os.path.join(RESULTS, f))) for f in sorted(os.listdir(RESULTS)) if f.endswith('.json')]
    groups = collections.defaultdict(list)
    for r in runs:
        groups[(r['pattern'], r['scenario'])].append(r)
    order = {s: i for i, s in enumerate(['base', 'burst', 'X3', 'X6', 'X7', 'X7r', 'X9', 'X8b', 'X11'])}
    print('| 패턴 | 시나리오 | run(오염) | stuck | 불일치 | 중복 효과 saga | 초과 효과 합 | 보상 saga(불량) | 재고 누수 | T_conv p50 중앙값 | T_conv p95 최대 | 지연 p50 / p95 중앙값 | load1 시작(VM/host) 최대 |')
    print('|---|---|---|---|---|---|---|---|---|---|---|---|---|')
    for (p, s), rs in sorted(groups.items(), key=lambda kv: (order[kv[0][1]], kv[0][0])):
        conv50 = [r['conv_p50'] for r in rs if r['conv_p50'] is not None]
        conv95 = [r['conv_p95'] for r in rs if r['conv_p95'] is not None]
        lat50 = [r['lat_p50'] for r in rs if r['lat_p50'] is not None]
        lat95 = [r['lat_p95'] for r in rs if r['lat_p95'] is not None]
        print(f"| ({p}) | {s} | {len(rs)}({sum(r['contaminated'] for r in rs)}) | {'/'.join(str(r['stuck']) for r in rs)} | "
              f"{'/'.join(str(r['inconsistent']) for r in rs)} | {'/'.join(str(r['dup_sagas']) for r in rs)} | "
              f"{sum(r['dup_excess'] for r in rs)} | {'/'.join(str(r.get('compensated')) + '(' + str(r.get('comp_bad')) + ')' for r in rs)} | "
              f"{'/'.join(str(r.get('stock_leak')) for r in rs)} | {fmt(statistics.median(conv50)) if conv50 else '-'} | "
              f"{fmt(max(conv95)) if conv95 else '-'} | {fmt(statistics.median(lat50), 3) if lat50 else '-'} / "
              f"{fmt(statistics.median(lat95), 3) if lat95 else '-'} | "
              f"{max(r['pre']['vm_load1'] for r in rs):.2f}/{max(r['pre']['host_load1'] for r in rs):.1f} |")


def add_run_args(run):
    run.add_argument('--patterns', default='a,c,d,c0,d0')
    run.add_argument('--scenarios', default='')
    run.add_argument('--reps', type=int, default=3)
    run.add_argument('--seed', type=int, default=192)
    run.add_argument('--rate', type=float, default=100)
    run.add_argument('--duration', type=float, default=12)
    run.add_argument('--crash-at', type=float, default=4)
    run.add_argument('--settle', type=float, default=10)
    run.add_argument('--deadline', type=float, default=DEADLINE_S)
    run.add_argument('--budget-min', type=float, default=0)
    run.add_argument('--evidence', action='store_true')
    run.add_argument('--trace', action='store_true')
    run.add_argument('--keep-topics', action='store_true', help='증거 run: Kafka UI 에서 topic 을 보도록 지우지 않는다')
    run.add_argument('--idx-base', type=int, default=0)
    run.add_argument('--gate-wait', type=float, default=30, help='run 시작 게이트(guard 0 + 스택 유휴 CPU 합 < VM 25%%)를 기다리는 최대 초. 넘으면 오염 표시 후 실행')
    run.add_argument('--lock-tag', default='', help='측정 잠금 tag(기본은 스택 tag). 각 run 시작 전에 보유자를 확인하고 아니면 중단')
    run.add_argument('--strict-gate', action='store_true', help='게이트를 못 넘기면 run 을 시작하지 않고 건너뜀(결과 파일 없음, 같은 명령으로 재개 시 다시 시도)')
    run.add_argument('--vm-gate', type=float, default=4.0, help='기록 전용(#1255 교정 전 규칙). 폐기 기준이 아니다. 이전 명령줄과 호환하려고 남김')
    run.add_argument('--host-gate', type=float, default=12.0, help='기록 전용(#1255 교정 전 규칙). 폐기 기준이 아니다')


def main():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest='cmd', required=True)
    up = sub.add_parser('up')
    up.add_argument('--evidence', action='store_true', help='Prometheus, Grafana, Image Renderer, Jaeger, Kafka UI 도 기동')
    up.add_argument('--lock-tag', default='', help='guard 에 넘길 측정 잠금 tag(기본은 스택 tag)')
    up.set_defaults(fn=cmd_up)
    sub.add_parser('down').set_defaults(fn=cmd_down)
    sub.add_parser('summary').set_defaults(fn=cmd_summary)
    sub.add_parser('evidence-load').set_defaults(fn=cmd_evidence_load)
    run = sub.add_parser('run')
    add_run_args(run)
    warm = sub.add_parser('warmup')
    add_run_args(warm)
    warm.add_argument('--max-windows', type=int, default=8)
    warm.set_defaults(fn=cmd_warmup)
    run.set_defaults(fn=cmd_run)
    args = parser.parse_args()
    args.fn(args)


if __name__ == '__main__':
    main()
