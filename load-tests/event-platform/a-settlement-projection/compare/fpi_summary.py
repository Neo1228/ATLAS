#!/usr/bin/env python3
"""fpi.sh 의 fpi.tsv 를 판정 표로 집계한다(EXP-189 재이행 3차 F1~F3).

사용: fpi_summary.py <OUT>/fpi.tsv
출력: 구간(s1~s3)마다 암별 capture 트랜잭션 1건당 wal_bytes, wal_fpi, FPI 바이트(fpi_size), 비, 증가분 중 FPI 비중.
FPI 비중 = (fpi_size 켜짐 - fpi_size 꺼짐) / (wal_bytes 켜짐 - wal_bytes 꺼짐), run 3개의 켜짐 중앙값과 꺼짐 중앙값으로 계산.
"""
import csv
import statistics
import sys
from collections import defaultdict

rows = list(csv.DictReader(open(sys.argv[1]), delimiter='\t'))
cell = defaultdict(list)  # (seg, arm) -> [row]
for r in rows:
    cell[(int(r['seg']), r['arm'])].append(r)


def per_txn(r, key):
    return float(r[key]) / int(r['txns'])


def stat(seg, arm, key):
    v = [per_txn(r, key) for r in cell[(seg, arm)]]
    return v


def med(v):
    return statistics.median(v) if v else float('nan')


def fmt(v):
    return ' / '.join(f'{x:,.0f}' for x in v)


segs = sorted({s for s, _ in cell})
print('capture 트랜잭션 1건당(구간 증가량 / txns), run별 값은 rep 1 / 2 / 3 순서')
print('| 구간 | 암 | wal_bytes B | wal_fpi 건 | fpi_size B | wal_records 건 | LSN 차 B | run별 wal_bytes |')
print('|---|---|---|---|---|---|---|---|')
for s in segs:
    for arm in ('a0', 'a3'):
        wb, wf, fs, wr, ls = (stat(s, arm, k) for k in ('wal_bytes', 'wal_fpi', 'fpi_size', 'wal_records', 'lsn_bytes'))
        print(f'| s{s} | {arm} | {med(wb):,.0f} | {med(wf):.3f} | {med(fs):,.0f} | {med(wr):.2f} | {med(ls):,.0f} | {fmt(wb)} |')

print()
print('| 구간 | wal_bytes 비(켜짐/꺼짐) | 비 범위(켜짐 최소/꺼짐 최대 ~ 켜짐 최대/꺼짐 최소) | 증가분 B | FPI 증가분 B | FPI 비중 | 켜짐과 꺼짐 완전 분리 |')
print('|---|---|---|---|---|---|---|')
for s in segs:
    on, off = stat(s, 'a3', 'wal_bytes'), stat(s, 'a0', 'wal_bytes')
    fon, foff = stat(s, 'a3', 'fpi_size'), stat(s, 'a0', 'fpi_size')
    if not on or not off:
        continue
    ratio = med(on) / med(off)
    lo, hi = min(on) / max(off), max(on) / min(off)
    delta = med(on) - med(off)
    fdelta = med(fon) - med(foff)
    share = fdelta / delta if delta else float('nan')
    sep = 'Y' if min(on) > max(off) or max(on) < min(off) else 'N'
    print(f'| s{s} | {ratio:.2f} | {lo:.2f} ~ {hi:.2f} | {delta:,.0f} | {fdelta:,.0f} | {share:.2f} | {sep} |')
