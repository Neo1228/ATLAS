#!/usr/bin/env python3
"""EXP-183 간섭 측정 GUI 증거: rep 1의 팔마다 그 팔의 구간(공백 없음)을 Grafana 패널로 렌더링한다.

실행 중인 간섭 스택(run.py up)의 Grafana(포트 ATLAS_GLOBAL_GRAFANA_PORT, 기본 13083)에 dashboard를 올리고, results의 start/end_epoch로
구간을 고정한다. 렌더러는 공식 grafana-image-renderer, 표준 라이브러리만 사용.
  capture-evidence.py [--rep 1] [--out DIR]
"""
import os as _os
import sys as _sys
_sys.path.insert(0, _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), '../lib'))
import atlas_local  # noqa: E402
import argparse, base64, glob, hashlib, json, os, subprocess, urllib.parse, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, '..', '..'))
CACHE = os.environ.get('INTERFERENCE_CACHE') or atlas_local.path('cache', 'interference')
EXPRS = {}
PORT = os.environ.get('ATLAS_GLOBAL_GRAFANA_PORT', '13083')
AUTH = 'Basic ' + base64.b64encode(f"admin:{os.environ.get('GRAFANA_PASSWORD', 'local-only-change-me')}".encode()).decode()
URL = f'http://127.0.0.1:{PORT}'


def api(path, body=None):
    req = urllib.request.Request(URL + path, json.dumps(body).encode() if body is not None else None,
                                 {'Content-Type': 'application/json', 'Authorization': AUTH})
    return json.load(urllib.request.urlopen(req, timeout=60))


def proxy_get(path):
    req = urllib.request.Request(URL + '/api/datasources/proxy/uid/atlas-prometheus' + path,
                                 headers={'Authorization': AUTH})
    return json.load(urllib.request.urlopen(req, timeout=60))


def tight_window(expr, start_ms, end_ms):
    """패널 쿼리가 값을 낸 표본 중 가장 긴 연속 구간(표본 간격 5 s, 공백 10 s 초과면 끊음)의 첫·마지막 시각만 창으로 돌려준다.
    다른 팔의 꼬리 표본과 팔 사이 공백이 창에 들어오지 않게 한다(빈 가장자리와 가운데 빈 구간 0)."""
    q = urllib.parse.urlencode({'query': expr, 'start': start_ms / 1000 - 30, 'end': end_ms / 1000 + 30, 'step': '5'})
    res = proxy_get('/api/v1/query_range?' + q)['data']['result']
    ts = sorted({float(v[0]) for r in res for v in r['values'] if v[1] not in ('NaN', '')})
    if not ts:
        return None
    segments, current = [], [ts[0]]
    for t in ts[1:]:
        if t - current[-1] > 10:
            segments.append(current)
            current = []
        current.append(t)
    segments.append(current)
    best = max(segments, key=len)
    return int(best[0] * 1000), int(best[-1] * 1000)


def panel_expr(panel_id):
    return EXPRS[panel_id]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--rep', type=int, default=1)
    ap.add_argument('--out', default=os.path.join(CACHE, 'evidence'))
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    api('/api/dashboards/db', {'dashboard': json.load(open(os.path.join(HERE, 'grafana', 'exp183-interference.json'))), 'overwrite': True})
    dash = json.load(open(os.path.join(HERE, 'grafana', 'exp183-interference.json')))
    EXPRS.update({p['id']: p['targets'][0]['expr'] for p in dash['panels'] if p.get('targets')})
    runs = [json.load(open(p)) for p in sorted(glob.glob(os.path.join(CACHE, 'results', '*.json')))]
    manifest = []
    stressed = {'A1', 'A1x', 'A2'}
    for r in sorted([r for r in runs if r['rep'] == a.rep], key=lambda r: r['start_epoch']):
        # 팔 사이에 앱 재시작·기동 대기 공백이 있어 팔마다 따로 렌더링한다(공백 없는 구간).
        pan_ms, pan_s = int(r['start_epoch'] * 1000), int(r['end_epoch'] * 1000)
        panels = ((1, 'checkout-p95'), (2, 'search-p95')) if r['arm'] in stressed else ((1, 'checkout-p95'),)
        for panel, name in panels:
            win = tight_window(panel_expr(panel), pan_ms, pan_s)
            if not win:
                print('skip(no series)', r['arm'], name)
                continue
            start, end = win
            out = os.path.join(a.out, f"exp183-interference-rep{a.rep}-{r['arm']}-{name}.png")
            env = dict(os.environ, EV_GRAFANA_PORT=PORT, RENDER_WIDTH='1600', RENDER_HEIGHT='720')
            subprocess.run([os.path.join(ROOT, 'load-tests/evidence/render-panel.sh'), 'exp183-interference', str(panel), str(start), str(end), out],
                           check=True, env=env, stdout=subprocess.DEVNULL)
            manifest.append({'file': os.path.basename(out), 'sha256': hashlib.sha256(open(out, 'rb').read()).hexdigest(),
                             'from_ms': start, 'to_ms': end, 'arm': r['arm'], 'config': r['config']})
    json.dump(manifest, open(os.path.join(a.out, 'manifest.json'), 'w'), indent=1)
    for m in manifest:
        print(m['sha256'], m['file'], m['from_ms'], m['to_ms'])


if __name__ == '__main__':
    main()
