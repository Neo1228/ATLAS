#!/usr/bin/env python3
"""EXP-183 saga 패턴 비교 구동기(호스트 쪽, 표준 라이브러리만 사용).

  run.py up                         인프라와 runner 기동, 스키마 생성
  run.py run [--patterns abcd] [--scenarios base,X1,...] [--reps 3] [--seed 183]
                                    행렬을 무작위 순서로 실행. 결과는 results 폴더에 run별 JSON으로 저장(재개 가능)
  run.py summary                    results 폴더의 JSON을 Markdown 표로 집계
  run.py down                       컨테이너와 볼륨 삭제

결과와 run 산출물은 저장소 밖($ATLAS_LOCAL/cache/saga-patterns)에 둔다. 비밀은 없다(합성 데이터, 로컬 전용).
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
import shutil
import statistics
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
CACHE = os.environ.get('SAGA_CACHE') or atlas_local.path('cache', 'saga-patterns')
OUT_DIR = os.path.join(CACHE, 'out')
RESULTS = os.path.expanduser(os.environ.get('SAGA_RESULTS', os.path.join(CACHE, 'results')))
PROJECT = 'atlas-saga'
COMPOSE = ['docker', 'compose', '-p', PROJECT, '-f', os.path.join(HERE, 'compose.yaml')]
ENV = dict(os.environ, OUT_DIR=OUT_DIR, EXP_TAG='saga-patterns')
ALL = {
    'a': ['base', 'X1', 'X2', 'X3', 'X4', 'X5', 'X9', 'X10'],
    'b': ['base', 'X1', 'X2', 'X3', 'X4', 'X5', 'X6', 'X7', 'X8', 'X9', 'X10'],
    'c': ['base', 'X1', 'X2', 'X3', 'X4', 'X5', 'X6', 'X7', 'X8', 'X9', 'X10'],
    'd': ['base', 'X1', 'X2', 'X3', 'X4', 'X5', 'X6', 'X7', 'X8', 'X9', 'X10'],
    'a1': ['base', 'X1', 'X2', 'X3', 'X4', 'X5', 'X9', 'X10'],   # 구 (a): Idempotency-Key를 SELECT한 뒤 효과 실행(EXP-183 #1245 이전의 기준 구현)
    'a2': ['base', 'X1', 'X2', 'X3', 'X4', 'X5', 'X9', 'X10'],   # 현재 (a)와 같음. EXP-183 #1245 결과 표의 이름
    'd1': ['base', 'X1', 'X2', 'X3', 'X4', 'X5', 'X6', 'X7', 'X8', 'X9', 'X10'],   # 구 (d): inbox를 효과 전에 삽입
    'd2': ['base', 'X1', 'X2', 'X3', 'X4', 'X5', 'X6', 'X7', 'X8', 'X9', 'X10'],   # (d)에서 inbox 삽입만 효과와 같은 transaction 끝으로 옮긴 변형
}
DEADLINE_S = 120


def sh(*args, check=True, **kw):
    r = subprocess.run(args, capture_output=True, text=True, env=ENV, **kw)
    if check and r.returncode != 0:
        sys.exit(f'{args[:4]} failed: {r.stderr[-500:]}')
    return r.stdout.strip()


def dx(*args, env=None):
    cmd = ['docker', 'exec']
    for k, v in (env or {}).items():
        cmd += ['-e', f'{k}={v}']
    return sh(*cmd, f'{PROJECT}-runner-1', *args)


def admin(mode, env=None):
    return dx('python', '/harness/saga.py', mode, env=env)


def pct(values, p):
    if not values:
        return None
    ordered = sorted(values)
    return ordered[max(0, min(len(ordered) - 1, int(round(p / 100 * len(ordered) + 0.5)) - 1))]


def vm_load1():
    return float(dx('cat', '/proc/loadavg').split()[0])


def skew():
    """VM 시계 - 호스트 시계(초)."""
    samples = []
    for _ in range(5):
        t0 = time.time()
        vm = float(dx('python', '-c', 'import time;print(time.time())'))
        t1 = time.time()
        samples.append(vm - (t0 + t1) / 2)
    return statistics.median(samples)


def scenario_env(pattern, scenario):
    env = {}
    role = {'X1': 'order' if pattern == 'c' else 'orch', 'X2': 'location', 'X3': 'payment',
            'X4': 'payment' if pattern == 'c' else 'orch', 'X5': 'order' if pattern == 'c' else 'orch'}
    if scenario in role:
        env.update(CRASH_ROLE=role[scenario], CRASH_POINT=scenario)
    if scenario == 'X6':
        env['DUP'] = '1'
    if scenario == 'X7':
        env['STALE'] = '1'
    if scenario == 'X10':
        env['SLOW_PROVIDER'] = '1'
    return env


def run_one(idx, pattern, scenario, rep, args, clock_skew):
    name = f'{idx:03d}-{pattern}-{scenario}-{rep}'
    result_path = os.path.join(RESULTS, name + '.json')
    if os.path.exists(result_path):
        return
    host_out = os.path.join(OUT_DIR, f'run-{idx}')
    shutil.rmtree(host_out, ignore_errors=True)
    os.makedirs(host_out)
    for _ in range(60):
        if vm_load1() < args.vm_gate and os.getloadavg()[0] < args.host_gate:
            break
        time.sleep(5)
    pre = {'vm_load1': vm_load1(), 'host_load1': os.getloadavg()[0]}
    admin('reset')
    env = {'PATTERN': pattern[0], 'RUN': f'r{idx}', 'OUT': f'/out/run-{idx}', 'RATE': str(args.rate),
           'DURATION': str(args.duration), 'CRASH_AT_S': str(args.crash_at), 'SETTLE_S': '6'}
    env.update(scenario_env(pattern, scenario))
    if pattern == 'd1':
        env['INBOX_LATE'] = '0'
    if pattern == 'a1':
        env['CLAIM_FIRST'] = '0'
    if args.trace:
        env['OTLP_URL'] = 'jaeger:4318'
    cmd = ['docker', 'exec']
    for k, v in env.items():
        cmd += ['-e', f'{k}={v}']
    log = open(os.path.join(host_out, 'supervisor.log'), 'w')
    proc = subprocess.Popen(cmd + [f'{PROJECT}-runner-1', 'python', '/harness/saga.py'], stdout=log, stderr=log, env=ENV)
    start_file = os.path.join(host_out, 'start_ts')
    for _ in range(300):
        if os.path.exists(start_file) and open(start_file).read().strip():
            break
        time.sleep(0.1)
    start_vm = float(open(start_file).read())
    start_host = start_vm - clock_skew
    inject_vm = None
    if scenario in ('X8', 'X9'):
        container, secs = (f'{PROJECT}-kafka-1', 20) if scenario == 'X8' else (f'{PROJECT}-pg-orch-1', 10)
        time.sleep(max(0, start_host + args.crash_at - time.time()))
        inject_vm = time.time() + clock_skew
        sh('docker', 'pause', container)
        time.sleep(secs)
        sh('docker', 'unpause', container)
    offered_file = os.path.join(host_out, 'offered')
    for _ in range(int(args.duration * 10) + 600):
        if os.path.exists(offered_file):
            break
        time.sleep(0.1)
    offered = int(open(offered_file).read())
    t_offered = time.time()
    state = {}
    while time.time() - t_offered < args.deadline:
        state = json.loads(admin('pending'))
        if state['total'] >= offered and state['pending'] == 0:
            break
        time.sleep(1)
    data = json.loads(admin('collect', env={'OUT': f'/out/run-{idx}'}))
    open(os.path.join(host_out, 'stop'), 'w').close()
    try:
        proc.wait(timeout=10)
    except subprocess.TimeoutExpired:
        proc.kill()
    post = {'vm_load1': vm_load1(), 'host_load1': os.getloadavg()[0]}
    kill_file = os.path.join(host_out, 'kill_ts')
    # 주입 전에 run이 끝나면 kill_ts가 빈 파일로 남는다(EXP-183 첫 행렬 run 007).
    kill_vm = float(open(kill_file).read()) if os.path.exists(kill_file) and open(kill_file).read().strip() else None
    result = analyze(pattern, scenario, offered, data, kill_vm, inject_vm, start_vm)
    if args.evidence and (kill_vm or inject_vm):
        admin('evidence', env={'PATTERN': pattern, 'SCENARIO': scenario, 'KILL_TS': repr(kill_vm or inject_vm), 'START_TS': repr(start_vm),
                               **({'OTLP_URL': 'jaeger:4318'} if args.trace else {})})
    result.update(name=name, idx=idx, pattern=pattern, scenario=scenario, rep=rep, pre=pre, post=post,
                  contaminated=pre['vm_load1'] >= args.vm_gate or pre['host_load1'] >= args.host_gate,
                  rate=args.rate, duration=args.duration)
    os.makedirs(RESULTS, exist_ok=True)
    with open(result_path, 'w') as handle:
        json.dump(result, handle)
    print(name, json.dumps({k: result[k] for k in ('stuck', 'inconsistent', 'dup_sagas', 'dup_excess', 'conv_p50', 'conv_p95')}),
          flush=True)


def declines(saga, pct_=5):
    import hashlib
    return int(hashlib.md5(saga.encode()).hexdigest(), 16) % 100 < pct_


def analyze(pattern, scenario, offered, data, kill_vm, inject_vm, start_vm):
    sagas = data['sagas']
    effects = data['effects']
    ref = kill_vm if kill_vm is not None else inject_vm
    stuck = inconsistent = dup_sagas = dup_excess = 0
    dup_ids = []
    latencies = []
    conv = []
    terminals = [s[3] for s in sagas if s[3]]
    for saga, state, created, terminal in sagas:
        e = effects.get(saga, {})
        if state not in ('COMPLETED', 'COMPENSATED'):
            stuck += 1
            continue
        latencies.append(terminal - created)
        expected = 'COMPENSATED' if declines(saga) else 'COMPLETED'
        r, rel, cap, led, ntf = (e.get(k, 0) for k in ('reserve', 'release', 'capture', 'ledger', 'notify'))
        if state != expected:
            inconsistent += 1
        elif state == 'COMPLETED' and not (r == 1 and rel == 0 and cap == 1 and led == 1 and ntf >= 1):
            inconsistent += 1
        elif state == 'COMPENSATED' and not (r - rel == 0 and cap == 0 and led == 0 and ntf == 0):
            inconsistent += 1
        excess = sum(max(0, n - 1) for n in e.values())
        if excess:
            dup_sagas += 1
            dup_ids.append(saga)
            dup_excess += excess
        if ref is not None and created <= ref < terminal:
            conv.append(terminal - ref)
    for saga, state, created, terminal in sagas:           # 비종료 saga의 중복 효과도 센다
        if state not in ('COMPLETED', 'COMPENSATED'):
            e = effects.get(saga, {})
            excess = sum(max(0, n - 1) for n in e.values())
            if excess:
                dup_sagas += 1
                dup_ids.append(saga)
                dup_excess += excess
    span = (max(terminals) - min(s[2] for s in sagas)) if terminals else None
    n_done = len(latencies)
    stats = data.get('stats', {})
    return {
        'offered': offered, 'created': len(sagas), 'completed': n_done, 'stuck': stuck + max(0, offered - len(sagas)),
        'inconsistent': inconsistent, 'dup_sagas': dup_sagas, 'dup_excess': dup_excess,
        'lat_p50': pct(latencies, 50), 'lat_p95': pct(latencies, 95), 'lat_p99': pct(latencies, 99),
        'throughput': (n_done / span) if span else None,
        'conv_n': len(conv), 'conv_p50': pct(conv, 50), 'conv_p95': pct(conv, 95), 'conv_max': max(conv) if conv else None,
        'kill_ts': kill_vm, 'inject_ts': inject_vm, 'start_ts': start_vm,
        'last_terminal_after_ref': (max(terminals) - ref) if (terminals and ref) else None,
        'dup_examples': dup_ids[:5],
        'dup_kinds': dict(collections.Counter(k for e in effects.values() for k, n in e.items() for _ in range(max(0, n - 1)))),
        'last_terminal_after_start': (max(terminals) - start_vm) if terminals else None,
        'stmt_per_saga': stats.get('stmt', 0) / max(len(sagas), 1), 'tx_per_saga': stats.get('tx', 0) / max(len(sagas), 1),
        'msg_per_saga': stats.get('msg', 0) / max(len(sagas), 1), 'bytes_per_saga': stats.get('bytes', 0) / max(len(sagas), 1),
        'dup_skipped': stats.get('dup_skipped', 0), 'stale_ignored': stats.get('stale_ignored', 0),
        'resend': stats.get('resend', 0), 'retry': stats.get('retry', 0),
        'provider_replayed': data.get('provider_replayed'), 'stock_delta': (data.get('stock_start', 0) - data['stock']) if data.get('stock') is not None else None,
        'notify_counter': data.get('notify_counter'),
    }


def cmd_up(args):
    sh('docker', 'build', '-q', '-t', 'atlas-saga-harness:local', HERE)
    os.makedirs(OUT_DIR, exist_ok=True)
    subprocess.run([*COMPOSE, 'up', '-d', '--wait'], check=True, env=ENV)
    print(admin('init'))


def cmd_evidence_load(args):
    """results JSON(오염·폐기 제외 폴더 그대로)를 evidence_result 표에 적재한다. Grafana 막대 패널의 입력이다."""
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
    sh('docker', 'exec', f'{PROJECT}-pg-orch-1', 'psql', '-q', '-U', 'saga', '-d', 'orch', '-c', sql)
    print(f'evidence_result: {len(rows)} rows')


def cmd_down(args):
    subprocess.run([*COMPOSE, 'down', '-v', '--remove-orphans'], check=True, env=ENV)


def cmd_run(args):
    patterns = re.findall(r'[ad][12]|[abcd]', args.patterns)
    matrix = []
    for p in patterns:
        for s in (args.scenarios.split(',') if args.scenarios else ALL[p]):
            if s in ALL[p]:
                for rep in range(1, args.reps + 1):
                    matrix.append((p, s, rep))
    random.Random(args.seed).shuffle(matrix)
    clock_skew = skew()
    print(f'matrix {len(matrix)} runs, seed {args.seed}, clock skew {clock_skew:.3f}s', flush=True)
    started = time.time()
    for idx, (p, s, rep) in enumerate(matrix, args.idx_base + 1):
        if args.budget_min and time.time() - started > args.budget_min * 60:
            print('budget reached; resume with the same arguments', flush=True)
            return
        run_one(idx, p, s, rep, args, clock_skew)


def fmt(v, digits=2):
    return '-' if v is None else (f'{v:.{digits}f}' if isinstance(v, float) else str(v))


def cmd_summary(args):
    runs = [json.load(open(os.path.join(RESULTS, f))) for f in sorted(os.listdir(RESULTS)) if f.endswith('.json')]
    groups = collections.defaultdict(list)
    for r in runs:
        groups[(r['pattern'], r['scenario'])].append(r)
    print('| 패턴 | 시나리오 | run 수(오염) | stuck(run별) | 불일치(run별) | 중복 효과 saga(run별) | 초과 효과(합) | T_conv p50(run별 중앙값) | T_conv p95(최대) | 종료까지(주입 후, 최대) |')
    print('|---|---|---|---|---|---|---|---|---|---|')
    for (p, s), rs in sorted(groups.items(), key=lambda kv: (kv[0][0], int(kv[0][1][1:]) if kv[0][1] != 'base' else 0)):
        if s == 'base':
            continue
        conv50 = [r['conv_p50'] for r in rs if r['conv_p50'] is not None]
        conv95 = [r['conv_p95'] for r in rs if r['conv_p95'] is not None]
        last = [r['last_terminal_after_ref'] for r in rs if r['last_terminal_after_ref'] is not None]
        print(f"| ({p}) | {s} | {len(rs)}({sum(r['contaminated'] for r in rs)}) | {'/'.join(str(r['stuck']) for r in rs)} | "
              f"{'/'.join(str(r['inconsistent']) for r in rs)} | {'/'.join(str(r['dup_sagas']) for r in rs)} | "
              f"{sum(r['dup_excess'] for r in rs)} | {fmt(statistics.median(conv50)) if conv50 else '-'} | "
              f"{fmt(max(conv95)) if conv95 else '-'} | {fmt(max(last)) if last else '-'} |")
    print('\n평시(base):\n')
    print('| 패턴 | run 수 | 완료 | 지연 p50 s | p95 s | p99 s | 처리량 saga/s | statement/saga | tx/saga | msg/saga | bytes/saga |')
    print('|---|---|---|---|---|---|---|---|---|---|---|')
    for (p, s), rs in sorted(groups.items()):
        if s != 'base':
            continue
        def med(key):
            vals = [r[key] for r in rs if r[key] is not None]
            return statistics.median(vals) if vals else None
        print(f"| ({p}) | {len(rs)} | {'/'.join(str(r['completed']) for r in rs)} | {fmt(med('lat_p50'), 3)} | {fmt(med('lat_p95'), 3)} | "
              f"{fmt(med('lat_p99'), 3)} | {fmt(med('throughput'), 1)} | {fmt(med('stmt_per_saga'), 1)} | {fmt(med('tx_per_saga'), 1)} | "
              f"{fmt(med('msg_per_saga'), 1)} | {fmt(med('bytes_per_saga'), 0)} |")


def main():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest='cmd', required=True)
    sub.add_parser('up').set_defaults(fn=cmd_up)
    sub.add_parser('down').set_defaults(fn=cmd_down)
    sub.add_parser('summary').set_defaults(fn=cmd_summary)
    sub.add_parser('evidence-load').set_defaults(fn=cmd_evidence_load)
    run = sub.add_parser('run')
    run.add_argument('--patterns', default='abcd')
    run.add_argument('--scenarios', default='')
    run.add_argument('--reps', type=int, default=3)
    run.add_argument('--seed', type=int, default=183)
    run.add_argument('--rate', type=float, default=100)
    run.add_argument('--duration', type=float, default=12)
    run.add_argument('--crash-at', type=float, default=4)
    run.add_argument('--deadline', type=float, default=DEADLINE_S)
    run.add_argument('--budget-min', type=float, default=0, help='이 시간(분)이 지나면 새 run을 시작하지 않는다(측정 잠금 짧게 잡기용, 같은 인자로 재개)')
    run.add_argument('--evidence', action='store_true', help='kill/pause 기준 시각과 saga 시각을 evidence_saga에 남긴다(GUI 증거 run용)')
    run.add_argument('--trace', action='store_true', help='증거 run 전용: 단계 span을 jaeger(profile evidence)로 보낸다. 행렬 측정에는 쓰지 않는다')
    run.add_argument('--idx-base', type=int, default=0, help='run 번호 시작값(증거 run이 행렬 run의 topic 이름과 겹치지 않게 100 등을 준다)')
    run.add_argument('--vm-gate', type=float, default=4.0)
    run.add_argument('--host-gate', type=float, default=12.0)
    run.set_defaults(fn=cmd_run)
    args = parser.parse_args()
    args.fn(args)


if __name__ == '__main__':
    main()
