"""Compare saved #1335 cells without contacting the app, database or Redis."""
from collections import Counter, defaultdict
from pathlib import Path
from statistics import median
import argparse
import json
import math


def read(path):
    return json.loads(path.read_text())


def rows(path):
    return [json.loads(line) for line in path.read_text().splitlines() if line.strip()]


def store(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + '\n')


def distribution(values):
    ordered = sorted(values)
    return {'n': len(ordered), **{f'p{q}': ordered[math.ceil(len(ordered) * q / 100) - 1] if ordered else None
                               for q in (50, 95, 99)}}


def diff(expected, got):
    before = dict(expected)
    actual = dict(got)
    errors = []
    if before.keys() - actual.keys():
        errors.append('missing')
    if actual.keys() - before.keys():
        errors.append('extra')
    if not errors and [x[0] for x in expected] != [x[0] for x in got]:
        errors.append('rank')
    for key in before.keys() & actual.keys():
        if before[key] != actual[key]:
            errors.append('variant_or_price')
            break
    return errors


def index_traces(records):
    requests = defaultdict(list)
    fills = defaultdict(list)
    for event in records:
        requests[event['id']].append(event)
    for rid, events in requests.items():
        started = [e for e in events if e['event'] == 'writing']
        prices = [e['asOf'] for e in events if e['event'] == 'priced']
        for event in events:
            if event['event'] != 'stored' or len(started) != 1:
                continue
            fills[(event['key'], event['value'])].append(
                (started[0]['at'], event['at'], rid, prices[0] if len(prices) == 1 else None))
    return requests, fills


def classify_trace(item, events, fills):
    if not events:
        return 'trace_missing'
    lookup = [i for i, e in enumerate(events) if e['event'] == 'read']
    price = [e['asOf'] for e in events if e['event'] == 'priced']
    resolver = [e['event'] for e in events if e['event'] in
                ('leader', 'fallback', 'filter', 'hit', 'wait_hit', 'recheck_hit')]
    item['resolver'] = resolver[-1] if resolver else 'direct'
    item['node'] = events[0]['node']
    item['asOf'] = price[-1] if price else None
    item['originHit'] = bool(lookup)
    if item['arm'] == 'A' and lookup:
        index = lookup[-1]
        hit = events[index]
        started = next((e['at'] for e in reversed(events[:index])
                        if e['event'] == 'read_start' and e['key'] == hit['key']), None)
        ended = next((e['at'] for e in reversed(events[:index])
                      if e['event'] == 'read_done' and e['key'] == hit['key']), None)
        if started is None or ended is None or not started <= ended <= hit['at']:
            return 'read_timing_missing'
        # Decoder/scheduler delay may separate actual Redis reads from emitted cache-hit lines.
        # If two identical writes could race the read, do not attribute to either producer.
        candidates = [f for f in fills[(hit['key'], hit['value'])] if f[0] <= ended]
        safe = [f for f in candidates if f[1] < started]
        if not safe:
            return 'producer_unknown'
        latest = max(safe, key=lambda f: f[1])
        if any(f[2] != latest[2] and f[1] >= latest[0] for f in candidates) or latest[3] is None:
            return 'producer_ambiguous'
        item['producer'] = latest[2]
        item['storedAsOf'] = latest[3]
        item['asOf'] = started
        item['cacheReadWindow'] = [started, ended]
    if item['asOf'] is None and item['arm'] == 'B':
        item['asOf'] = next((e['at'] for e in events if e['event'] == 'empty_rank'), None)
    return None if item['asOf'] is not None else 'pricing_missing'


def clock_bounds(meta, observations, traces):
    # Before/after VM clock probes give a conservative host→VM offset interval.
    samples = meta['clock_before'] + meta['clock_after']
    low = max(s[0] for s in samples) - 1
    high = min(s[1] for s in samples) + 1
    for row in observations:
        if row['layer'] in ('HIT', 'REVALIDATED') or row['status'] != 200:
            continue
        for event in traces.get(row['id'], []):
            low = max(low, event['at'] - row['end'] - 1)
            high = min(high, event['at'] - row['start'] + 1)
    return low, high


def phase(stamp, meta):
    if stamp < meta['sale_start']:
        return 'before'
    return 'during' if stamp < meta['sale_end'] else 'after'


def evaluate(item, meta, oracle, traces, fills, bounds, grace):
    low, high = bounds
    if item['status'] != 200 or item['items'] is None:
        return 'http_or_payload_error'
    reason = classify_trace(item, traces.get(item['id']), fills)
    if reason:
        return reason
    if item['arm'] == 'O' and (item['originHit'] or item['layer'] in ('HIT', 'REVALIDATED')):
        return 'cached_oracle'
    if item['arm'] == 'B':
        if item['layer'] in ('HIT', 'REVALIDATED', 'STALE', 'UPDATING') or 'no-store' not in item['policy']:
            return 'unsafe_sharing'
        if item['max'] is not None and item['resolver'] != 'filter':
            return 'filter_cache'
    if item['layer'] in ('STALE', 'UPDATING'):
        return 'stale_delivery'
    key = f":{item['queryIndex']}:{int(item['max'] is not None)}"
    lo = item['start'] + low
    hi = item['start'] + high
    item['spansBoundary'] = phase(lo, meta) != phase(item['end'] + high, meta)
    if item['route'] == 'origin':
        expected = oracle[phase(item['asOf'], meta) + key]
        if 'cacheReadWindow' in item and expected != oracle[phase(item['cacheReadWindow'][1], meta) + key]:
            return 'clock_unknown'
    else:
        left = oracle[phase(lo, meta) + key]
        right = oracle[phase(hi, meta) + key]
        if left != right:
            return 'clock_unknown'
        expected = left
    item['differences'] = diff(expected, item['items'])
    if not item['differences']:
        return 'correct'
    if item['route'] == 'edge':
        if item['spansBoundary']:
            return 'in_flight_mismatch'
        if any(boundary <= lo and hi < boundary + grace
               for boundary in (meta['sale_start'], meta['sale_end'])):
            return 'inside_grace'
    return 'wrong'


def probe_window(observations, meta, offset):
    result = {}
    for name in ('sale_start', 'sale_end'):
        boundary = meta[name]
        segment = sorted((i for i in observations if -1200 <= i['start'] + offset - boundary <= 3000),
                         key=lambda i: i['start'])
        bad = [i['start'] + offset - boundary for i in segment
               if i['start'] + offset >= boundary and i.get('differences')]
        last = max(bad) if bad else None
        first_after = next((i['start'] + offset - boundary for i in segment
                            if i['start'] + offset - boundary > (last if bad else -1)
                            and i['outcome'] == 'correct'), None)
        # An expired response arriving after the edge is a separate positive control.
        injected = any(i.get('slow') and i.get('asOf') is not None
                       and i['asOf'] < boundary < i['end'] + offset - 1000 for i in segment)
        result[name] = dict(lastWrongMs=last, normalUpperBoundMs=first_after,
                            delayedProducerStraddled=injected, probes=len(segment))
    return result


def compare(folder, meta, reference, design, grace):
    issues, failures = [], []
    obs = rows(folder / 'requests.jsonl')
    events = rows(folder / 'trace.jsonl')
    traces, fills = index_traces(events)
    bounds = clock_bounds(meta, obs, traces)
    if bounds[0] > bounds[1]:
        issues.append('clock_drift')
    if meta['digest'] != reference['digest'] or any(meta[k] != design[k] for k in
                                                   ('filter', 'rate', 'duration', 'seed', 'vus', 'warm')):
        issues.append('input_drift')
    if len({i['seq'] for i in obs}) != len(obs) or any(i['run'] != meta['run'] or
            i['arm'] != meta['arm'] or i['route'] != meta['route'] for i in obs):
        issues.append('identity_or_sequence')
    histogram = Counter()
    durations = defaultdict(list)
    differences = Counter()
    by_query = defaultdict(Counter)
    with (folder / 'joined.jsonl').open('w') as joined, (folder / 'exceptions.jsonl').open('w') as bad:
        for item in obs:
            outcome = evaluate(item, meta, reference['items'], traces, fills, bounds, grace)
            item['outcome'] = outcome
            histogram[outcome] += 1
            differences.update(item.get('differences', []))
            filtered = 'range' if item['max'] is not None else 'all'
            by_query[str(item['queryIndex']) + ':' + filtered][outcome] += 1
            if item['status'] == 200:
                layer = 'edge_hit' if item['layer'] == 'HIT' else item.get('resolver', 'unknown')
                durations[layer + ':' + filtered].append(item['duration'])
            print(json.dumps(item), file=joined)
            if outcome != 'correct':
                print(json.dumps(item), file=bad)
    for reason in ('trace_missing', 'pricing_missing', 'producer_unknown', 'producer_ambiguous', 'read_timing_missing', 'clock_unknown', 'cached_oracle'):
        if histogram[reason]:
            issues.append(reason)
    if any(histogram[x] for x in ('wrong', 'unsafe_sharing', 'stale_delivery', 'filter_cache')):
        failures.append('freshness')
    if histogram['http_or_payload_error']:
        failures.append('http_or_payload_error')
    comparable = sum(histogram[k] for k in ('correct', 'wrong', 'inside_grace', 'in_flight_mismatch'))
    mismatch_count = comparable - histogram['correct']
    result = dict(run=meta['run'], pair=meta['pair'], route=meta['route'], arm=meta['arm'],
                  kind=meta['kind'], clockOffsetMs=bounds, outcomes=histogram, differences=differences,
                  latencyByLayerAndFilter={k: distribution(v) for k, v in durations.items()},
                  countsByQuery=by_query, invalid=issues, failed=failures, compared=comparable,
                  mismatchRate=mismatch_count / comparable if comparable else None)
    if meta['kind'] == 'probe':
        windows = probe_window(obs, meta, sum(bounds) / 2)
        result['windows'] = windows
        if meta['arm'] == 'A' and meta['route'] == 'edge':
            for boundary in (meta['sale_start'], meta['sale_end']):
                slow_ids = {i['id'] for i in obs if i.get('slow') and abs(i['start'] + sum(bounds) / 2 - boundary) < 1000}
                if not any(i['layer'] == 'HIT' and i['id'] in slow_ids for i in obs):
                    issues.append('no_delayed_edge_hit')
        if not all(w['delayedProducerStraddled'] and w['probes'] == 36 for w in windows.values()):
            issues.append('missing_slow_control')
        return result
    summary = read(folder / 'k6.json')
    offered = meta['offered']
    dropped = summary['dropped']
    unfinished = offered - len(obs) - dropped
    if (summary['returned'] != len(obs) or summary['http'] < len(obs) or unfinished < 0
            or any(summary[k] != meta[k] for k in ('filter', 'rate', 'vus'))):
        issues.append('accounting_or_log_loss')
    if obs and abs(min(i['start'] for i in obs) - meta['target_start']) > 1000:
        issues.append('arrival_clock_skew')
    if not obs or any(i['queryIndex'] != i['seq'] % 8 or
                      (i['max'] is not None) != (i['seq'] // 8 % 10 < meta['filter'] // 10) for i in obs):
        issues.append('workload_drift')
    if not all(any(i['queryIndex'] == 2 and phase(i['start'], meta) == p and i.get('asOf') is not None
                   for i in obs) for p in ('before', 'during', 'after')):
        issues.append('no_transition_coverage')
    if meta['arm'] == 'B' and meta['filter'] < 100 and not any(
            i.get('originHit') and i['queryIndex'] == 2 and i['max'] is None for i in obs):
        issues.append('no_candidate_rank_hit')
    if meta['arm'] == 'A':
        if not any(i.get('originHit') and i['queryIndex'] == 2 for i in obs):
            issues.append('no_target_redis_hit')
        if meta['route'] == 'edge' and not any(i['layer'] == 'HIT' and i['queryIndex'] == 2 for i in obs):
            issues.append('no_target_edge_hit')
    latency = distribution([i['duration'] for i in obs if i['status'] == 200])
    result.update(offered=offered, dropped=dropped, unfinished=unfinished, returned=len(obs),
                  correctCompletion=histogram['correct'] / offered, dropRate=dropped / offered,
                  latency=latency, httpStatus=Counter(i['status'] for i in obs))
    if latency['p95'] is None or latency['p95'] >= 300 or dropped / offered >= 0.01 or unfinished > 0:
        failures.append('capacity')
    return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--input', type=Path, required=True)
    parser.add_argument('--edge-grace-ms', type=int, default=1000, choices=[1000])
    args = parser.parse_args()
    root = args.input
    design = read(root / 'design.json')
    reference = read(root / 'oracle.json')
    expected = {f'{pair:02d}-{arm}-{route}-load' for pair in range(1, design['pairs'] + 1)
                for arm in 'OAB' for route in ('origin', 'edge')}
    expected |= {f'00-{arm}-{route}-probe' for arm in 'OAB' for route in ('origin', 'edge')}
    results = {}
    for record in sorted(root.glob('*/meta.json')):
        meta = read(record)
        if meta['kind'] == 'oracle' or not meta.get('complete'):
            continue
        if record.parent.name != meta['run'] or meta['run'] not in expected:
            raise SystemExit('unexpected cell')
        results[meta['run']] = compare(record.parent, meta, reference, design, args.edge_grace_ms)
    missing = sorted(expected - set(results))
    invalid = {name: cell['invalid'] for name, cell in results.items() if cell['invalid']}
    failed = {name: cell['failed'] for name, cell in results.items() if cell['failed']}
    deltas = {}
    for route in ('origin', 'edge'):
        for key in ('p95', 'correctCompletion', 'dropRate'):
            values = []
            for pair in range(1, design['pairs'] + 1):
                a, b = [results.get(f'{pair:02d}-{arm}-{route}-load') for arm in 'AB']
                if not a or not b or a['invalid'] or b['invalid']:
                    continue
                x, y = (a['latency']['p95'], b['latency']['p95']) if key == 'p95' else (a[key], b[key])
                if x is not None and y is not None:
                    values.append(y - x)
            if values:
                deltas[route + ':' + key] = dict(values=values, minimum=min(values),
                                                median=median(values), maximum=max(values))
    # A is the falsification target, not a pass gate. O may miss the load target but must be correct.
    blocked = any(c['arm'] == 'B' and c['failed'] or c['arm'] == 'O' and 'freshness' in c['failed']
                  for c in results.values())
    baseline_was_wrong = any(c['arm'] == 'A' and 'freshness' in c['failed'] for c in results.values())
    verdict = ('INVALID' if missing or invalid else 'FAIL' if blocked else
               'CANDIDATE_ONLY' if baseline_was_wrong else 'KEEP_BASELINE')
    store(root / 'comparison.json', dict(verdict=verdict, missing=missing, invalid=invalid, failed=failed,
                                         pairedBminusA=deltas, results=results))
    print(verdict, root / 'comparison.json')
    return {'CANDIDATE_ONLY': 0, 'KEEP_BASELINE': 0, 'FAIL': 1, 'INVALID': 2}[verdict]


if __name__ == '__main__':
    raise SystemExit(main())
