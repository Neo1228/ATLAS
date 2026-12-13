#!/usr/bin/env bash
# 부하 워밍업 윈도 한 개(#1255, run-gate.sh warmup 이 부른다): 알림 40건/s + 감사 40건/s 를 15초 넣고 전달 지연 p95(초)를 마지막 줄에 출력한다.
#   warm-window.sh <tag>
# 부하는 판정 run 이 쓰지 않는 계정 48,001 이후(윈도 번호 x 600개 간격, 3 윈도마다 되돌아감: seed 50000 이면 48,001~49,800 범위)만 쓰고, 윈도마다 reset 한다. 스택은 seed 50000 으로 올라와 있어야 한다.
# 도착률 40건/s 는 saturate 로 잰 μ(처리율)의 절반 이하이므로 대기열이 쌓이지 않는 구간이다(ρ < 1).
set -uo pipefail
cd "$(dirname "$0")/../../.."
tag="${1:?tag}"; n="${WINDOW_N:-1}"
H="python3 load-tests/event-platform/c-notification-consumer/harness.py $tag"
$H reset >/dev/null
$H load 40 40 15 $((48001 + ((n - 1) % 3) * 600)) >/dev/null
$H wait 600 600 120 >/dev/null
$H report 600 | python3 -c 'import json,sys; print(json.load(sys.stdin)["delivery_delay_s"]["p95"])'
