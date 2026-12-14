#!/usr/bin/env python3
"""EXP-183 saga 수렴 패널을 공식 grafana-image-renderer로 1600x720 PNG로 캡처한다(표준 라이브러리만 사용).

  capture-evidence.py [--out DIR]

compose profile evidence의 Grafana(기본 127.0.0.1:13184)에서 saga-convergence 대시보드의 패널을 렌더링한다.
시계열 패널의 창은 쿼리의 첫·마지막 표본(주입 -4s ~ +16s, X8은 +56s, X9는 +12s)에 맞춘다. 막대 패널은 시간 축이 없다.
"""
import os as _os
import sys as _sys
_sys.path.insert(0, _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), '../lib'))
import atlas_local  # noqa: E402
import argparse, hashlib, json, os, subprocess

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, '..', '..'))
T0 = 1767225660          # 대시보드 쿼리의 t=0(2026-01-01T00:01:00Z)
PANELS = [
    (1, 'x1-inflight', (T0 - 4, T0 + 16)), (2, 'x8-inflight', (T0 - 4, T0 + 56)),
    (3, 'x1-tconv', None), (4, 'x3-tconv', None), (5, 'x8-tconv', None), (6, 'x6-duplicate-effects', None),
    (7, 'x3-stuck', None), (8, 'x9-inflight', (T0 - 4, T0 + 12)), (9, 'x9-duplicate-effects', None),
]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--out', default=atlas_local.path('cache', 'saga-patterns', 'evidence'))
    ap.add_argument('--only', default='', help='쉼표로 구분한 패널 id만 캡처(예: 7,8,9)')
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    port = os.environ.get('SAGA_GRAFANA_PORT', '13184')
    manifest = []
    only = {int(x) for x in a.only.split(',') if x}
    for panel, name, window in PANELS:
        if only and panel not in only:
            continue
        start, end = window or (T0 - 4, T0 + 16)
        out = os.path.join(a.out, f'exp183-saga-{name}.png')
        env = dict(os.environ, GRAFANA_URL=f'http://127.0.0.1:{port}', RENDER_WIDTH='1600', RENDER_HEIGHT='720')
        subprocess.run([os.path.join(ROOT, 'load-tests/evidence/render-panel.sh'), 'saga-convergence', str(panel),
                        str(start), str(end), out], check=True, env=env, stdout=subprocess.DEVNULL)
        manifest.append({'file': os.path.basename(out), 'sha256': hashlib.sha256(open(out, 'rb').read()).hexdigest(),
                         'from_epoch': start, 'to_epoch': end})
    json.dump(manifest, open(os.path.join(a.out, 'manifest.json'), 'w'), indent=1)
    for m in manifest:
        print(m['sha256'], m['file'], m['from_epoch'], m['to_epoch'])


if __name__ == '__main__':
    main()
