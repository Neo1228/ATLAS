#!/usr/bin/env python3
"""pgbench 트랜잭션 로그(-l)를 암·종류별 p50/p95/tps 로 집계한다. 로그 열: client tx time(us) script epoch usec [lag]."""
import glob, os, statistics, sys

out, warmup = sys.argv[1], float(sys.argv[2])


def load(path):
    rows = []
    if not os.path.exists(path):
        return rows
    for line in open(path):
        p = line.split()
        if len(p) < 6:
            continue
        rows.append((int(p[4]) + int(p[5]) / 1e6, int(p[2]) / 1000.0, int(p[3])))
    return rows


def pct(values, q):
    values = sorted(values)
    return values[min(len(values) - 1, int(q * len(values)))] if values else float('nan')


def stats(rows):
    if not rows:
        return None
    t0 = min(r[0] for r in rows) + warmup
    kept = [r for r in rows if r[0] >= t0]
    if not kept:
        return None
    span = max(r[0] for r in kept) - t0
    lat = [r[1] for r in kept]
    return dict(n=len(kept), p50=pct(lat, 0.50), p95=pct(lat, 0.95), p99=pct(lat, 0.99), tps=len(kept) / span if span else 0)


table = {}
for d in sorted(glob.glob(os.path.join(out, '*_r*'))):
    if not os.path.isdir(d):
        continue
    meta = dict(line.strip().split('=', 1) for line in open(os.path.join(d, 'meta.txt')) if '=' in line)
    key = (meta['arm'], meta['kind'])
    w = stats(load(os.path.join(d, 'w.log')))
    r_rows = load(os.path.join(d, 'r.log'))
    # 읽기 로그의 script_no 0 = balance, 1 = period
    rb = stats([x for x in r_rows if x[2] == 0])
    rp = stats([x for x in r_rows if x[2] == 1])
    refresh = []
    rf = os.path.join(d, 'refresh_seconds.txt')
    if os.path.exists(rf):
        refresh = [float(x) for x in open(rf).read().split()]
    # #1255 교정: gate(run-gate.sh: guard 0 + 스택 유휴 CPU < VM 25%) 가 있는 run 은 그 결과가 clean 이다. load1 은 기록만 한다.
    # gate 줄이 없는 이전 run(교정 전)은 옛 규칙(시작 load1 < 8, 끝 load1 <= 12)으로만 판정하고 legacy 로 센다.
    legacy = 'gate' not in meta
    clean = (float(meta.get('load1_start', 0)) < 8 and float(meta.get('load1_end', 0)) <= 12) if legacy else meta['gate'] == 'CLEAN'
    table.setdefault(key, []).append(dict(round=meta['round'], w=w, rb=rb, rp=rp, refresh=refresh, clean=clean, legacy=legacy,
                                          load=(meta.get('load1_start'), meta.get('load1_end')), other=meta.get('other_stack', '')))

fmt = lambda s, k: f"{s[k]:.2f}" if s else '-'
print('| arm | kind | round | clean | load1 start/end | write p50 ms | write p95 ms | write tps | bal p50 | bal p95 | period p50 | period p95 | refresh s |')
print('|---|---|---|---|---|---|---|---|---|---|---|---|---|')
for (arm, kind), runs in sorted(table.items()):
    for run in runs:
        print(f"| {arm} | {kind} | {run['round']} | {('Y' if run['clean'] else 'N') + ('(legacy)' if run['legacy'] else '')} | {run['load'][0]}/{run['load'][1]} | "
              f"{fmt(run['w'], 'p50')} | {fmt(run['w'], 'p95')} | {fmt(run['w'], 'tps')} | "
              f"{fmt(run['rb'], 'p50')} | {fmt(run['rb'], 'p95')} | {fmt(run['rp'], 'p50')} | {fmt(run['rp'], 'p95')} | "
              f"{','.join(f'{x:.1f}' for x in run['refresh']) or '-'} |")
print()
print('| arm | kind | n clean | write p50 median | write p95 median | bal p95 median | period p95 median |')
print('|---|---|---|---|---|---|---|')
for (arm, kind), runs in sorted(table.items()):
    cl = [r for r in runs if r['clean'] and r['w']]
    med = lambda key, sub: f"{statistics.median([r[key][sub] for r in cl if r[key]]):.2f}" if any(r[key] for r in cl) else '-'
    print(f"| {arm} | {kind} | {len(cl)}/{len(runs)} | {med('w', 'p50')} | {med('w', 'p95')} | {med('rb', 'p95')} | {med('rp', 'p95')} |")

# H4 쌍 비: 같은 round(쌍 번호)의 a0:W 와 a3:W. 어느 한쪽 시작 load1 이 8 이상이면 별도 표시.
pairs = {}
for (arm, kind), runs in table.items():
    if kind != 'W' or arm not in ('a0', 'a3'):
        continue
    for run in runs:
        if run['w']:
            pairs.setdefault(run['round'], {})[arm] = run
if pairs:
    print()
    print('| pair | order | load1 start a0/a3 | clean | p50 a0 | p50 a3 | p50 ratio a3/a0 | p95 ratio | tps a0/a3 |')
    print('|---|---|---|---|---|---|---|---|---|')
    ratios = []
    for rnd in sorted(pairs, key=int):
        pr = pairs[rnd]
        if 'a0' not in pr or 'a3' not in pr:
            continue
        a0, a3 = pr['a0'], pr['a3']
        # 짝의 두 run 이 모두 clean 이어야 한다(gate 가 있으면 gate, 없으면 옛 load1 규칙: run 단위 clean 에 이미 반영돼 있다).
        clean = a0['clean'] and a3['clean']
        order = 'AB' if True else ''
        r50 = a3['w']['p50'] / a0['w']['p50']
        r95 = a3['w']['p95'] / a0['w']['p95']
        if clean:
            ratios.append(r50)
        meta = open(os.path.join(out, f"a0_W_r{rnd}", 'meta.txt')).read()
        order = 'a0 먼저' if 'order=ab' in meta else 'a3 먼저'
        print(f"| {rnd} | {order} | {a0['load'][0]}/{a3['load'][0]} | {'Y' if clean else 'N'} | {a0['w']['p50']:.2f} | {a3['w']['p50']:.2f} | "
              f"{r50:.3f} | {r95:.3f} | {a0['w']['tps']:.1f}/{a3['w']['tps']:.1f} |")
    if ratios:
        print(f"\nclean 쌍 {len(ratios)}개 p50 비: 중앙값 {statistics.median(ratios):.3f}, 최대 {max(ratios):.3f}, 최소 {min(ratios):.3f}")
