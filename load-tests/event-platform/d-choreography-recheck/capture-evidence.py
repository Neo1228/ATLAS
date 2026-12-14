#!/usr/bin/env python3
"""EXP-192 GUI 증거 캡처(표준 라이브러리만 사용). evidence profile 스택(run.py up --evidence)에서 실행한다.

  capture-evidence.py grafana [--out DIR]       Grafana 패널 9개를 공식 grafana-image-renderer 로 1600x720 PNG 로 캡처
  capture-evidence.py url <url> <name> [--out DIR]   Kafka UI, Jaeger 화면을 headless Chrome 으로 캡처(capture-url.sh)

Grafana 시계열 패널의 시간 창은 쿼리의 첫·마지막 표본에 맞춘 절대 epoch(2026-01-01T00:01:00Z 기준 t=0).
"""
import os as _os
import sys as _sys
_sys.path.insert(0, _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), '../../lib'))
import atlas_local  # noqa: E402
import argparse
import hashlib
import os
import subprocess

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, '..', '..', '..'))
T0 = 1767225660
PANELS = [(1, 'x11-inflight', (T0 - 4, T0 + 30)), (2, 'x8b-inflight', (T0 - 4, T0 + 60)), (3, 'stuck', None),
          (4, 'duplicate-effects', None), (5, 'saga-latency-p95', None), (6, 'tconv-p95', None),
          (7, 'saturation-mu', None), (8, 'rho-latency-p95', None), (9, 'boundary-tconv', None)]


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest='cmd', required=True)
    g = sub.add_parser('grafana')
    g.add_argument('--out', default=atlas_local.path('cache', 'd192', 'evidence'))
    g.add_argument('--only', default='')
    u = sub.add_parser('url')
    u.add_argument('url')
    u.add_argument('name')
    u.add_argument('--out', default=atlas_local.path('cache', 'd192', 'evidence'))
    u.add_argument('--size', default='1600x1000')
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    if a.cmd == 'url':
        w, h = a.size.split('x')
        out = os.path.join(a.out, f'exp192-{a.name}.png')
        subprocess.run([os.path.join(ROOT, 'load-tests/evidence/capture-url.sh'), a.url, out, w, h], check=True)
        print(hashlib.sha256(open(out, 'rb').read()).hexdigest(), out)
        return
    port = os.environ.get('EV_D_GRAFANA_PORT', '23192')
    only = {int(x) for x in a.only.split(',') if x}
    for panel, name, window in PANELS:
        if only and panel not in only:
            continue
        start, end = window or (T0 - 4, T0 + 40)
        out = os.path.join(a.out, f'exp192-grafana-{name}.png')
        env = dict(os.environ, GRAFANA_URL=f'http://127.0.0.1:{port}', RENDER_WIDTH='1600', RENDER_HEIGHT='720')
        subprocess.run([os.path.join(ROOT, 'load-tests/evidence/render-panel.sh'), 'saga-recheck-192', str(panel),
                        str(start), str(end), out], check=True, env=env, stdout=subprocess.DEVNULL)
        print(hashlib.sha256(open(out, 'rb').read()).hexdigest(), out, start, end)


if __name__ == '__main__':
    main()
