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
    clean = float(meta.get('load1_start', 0)) < 8 and float(meta.get('load1_end', 0)) <= 12
    table.setdefault(key, []).append(dict(round=meta['round'], w=w, rb=rb, rp=rp, refresh=refresh, clean=clean,
                                          load=(meta.get('load1_start'), meta.get('load1_end')), other=meta.get('other_stack', '')))

fmt = lambda s, k: f"{s[k]:.2f}" if s else '-'
print('| arm | kind | round | clean | load1 start/end | write p50 ms | write p95 ms | write tps | bal p50 | bal p95 | period p50 | period p95 | refresh s |')
print('|---|---|---|---|---|---|---|---|---|---|---|---|---|')
for (arm, kind), runs in sorted(table.items()):
    for run in runs:
        print(f"| {arm} | {kind} | {run['round']} | {'Y' if run['clean'] else 'N'} | {run['load'][0]}/{run['load'][1]} | "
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
