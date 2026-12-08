# EXP-150: hot-sku polling k6 메모리 한계

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2,000 req/s`, VU `MAX_VUS 6,000`, S/P `-`

- 상태: ◐ 1차 측정 — 3g→6g 개선, 2,000/s 완료 미달
- 날짜: 2026-12-04
- 관련: [#963](https://github.com/Neo1228/ATLAS/issues/963), [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md), [EXP-149](EXP-149-status-polling-and-observability-overhead.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 2,000 req/s |
| VU/thread | MAX_VUS 6,000 |
| duration | 60s |
| dataset | stock 1,000 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | Completion unmet at 1,815.6/s |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 목적

- 5초 polling 2,000/s에서 앱 CPU, Hikari, gate와 k6 VU/메모리 병목 분리
- k6 메모리 상한 3g→6g의 dropped, p95 변화 확인

## 조건

- 2×2 2,000/s, 60s, `POLL=1`, `POLL_INTERVAL_MS=5000`, `MAX_VUS=6000`, `GATE=redis`, app 3 CPU, Hikari 10, stock 1,000
- 같은 Docker network의 Prometheus 2s scrape, 공식 image renderer panel 캡처

## 결과

| arm | k6 메모리 | iterations | dropped | 완료/s (drain 포함) | 완료/s (60s 창) | p95 | p99 | 202 | 409 | 503 | Hikari pending max |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| baseline | 3g | 100,428 | 19,580 | 1,180 | 1,673.8 | 1,963.5ms | 3,206.9ms | 1,826 | 96,714 | 31 | 21 |
| memory | 6g | 108,936 | 11,018 | 1,298 | 1,815.6 | 461.0~547.1ms | 2,644.0~3,060.8ms | 1,209 | 107,714 | 13 | 0 |

- baseline k6 `vusMax` 1,404, 6g 757~1,114, dropped 19,580→11,018, p95 1.96s→0.46~0.55s
- 앱 CPU 두 arm 약 60%, baseline Hikari pending 21→6g 0. 5초 polling 1차 병목은 앱 CPU가 아니라 k6 VU/메모리와 202 처리 구간의 DB 대기
- pool 20 arm p95 32~33s, gate command timeout 1s arm p95 24~26s로 악화, 용량 근거에서 제외
- stock 1,000에서 409 다수는 정상, 202는 admitted 1,000을 소폭 초과, fail-open 증폭은 baseline에서 관측
- 계산 기준
  - 완료/s(60s 창) = iterations ÷ 60s: `100,428/60 = 1,673.8`, `108,936/60 = 1,815.6`
  - 완료/s(drain 포함) = iterations ÷ (60s + 종료 배출): `100,428/85.1 = 1,180`, `108,936/83.9 = 1,298`. 기존 표는 배출 구간을 포함한 분모를 사용
  - 완료율(60s 창) = 완료/s ÷ 2,000: `1,673.8/2,000 = 83.7%`, `1,815.6/2,000 = 90.8%`
  - dropped율 = dropped ÷ `2,000 × 60 = 120,000` offered: `19,580/120,000 = 16.3%`, `11,018/120,000 = 9.2%`
  - 합계 검산: 6g `108,936 + 11,018 = 119,954`로 offered 120,000 대비 46건 미집계

## GUI 캡처

- baseline Hikari pending 21, max 10
- 6g Hikari pending 0, max 10
- 3g/6g RPS 2,000 req/s plateau, 202 초반 200/s, 이후 409 우세

![baseline Hikari](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1002/hot-sku-baseline-hikari.png)

![6g Hikari](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1002/hot-sku-mem6-hikari.png)

![baseline RPS](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1002/hot-sku-baseline-rps.png)

![6g RPS](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1002/hot-sku-mem6-rps.png)

## 변경

- hot-sku runner: `POLL=1`이고 `K6_MEM_LIMIT` 미설정이면 `6g` 기본
- 3g 기본은 VU를 약 1,400에서 막아 5초 polling dropped 증가

## 근거 보강

- 주장/결정: k6 메모리 `3g→6g`에서 dropped `19,580→11,018`, 세션 p95 `1.96s→0.46–0.55s`, 완료 `1,673.8→1,815.6/s`(60s 창; drain 포함 `1,180→1,298/s`), 2,000/s 미달
- 측정 환경/표본: 2×2 `2,000/s` 60s, `POLL=1`, `POLL_INTERVAL_MS=5000`, `MAX_VUS=6000`, `GATE=redis`, app 3 CPU, Hikari 10, stock 1,000; arm당 1회
- 가정/가설: 1차 병목이 앱 CPU가 아니라 k6 VU/메모리와 202 구간 DB 대기라는 가설 — k6 `vusMax` `1,404→757~1,114`, 앱 CPU 양 arm 약 60% 유지로 지지
- 공식/재계산: dropped 감소 `(19,580 − 11,018) / 19,580 = 43.7%`; offered `2,000 × 60 = 120,000` 대비 dropped `16.3% → 9.2%`; 60s 창 완료율 `1,673.8/2,000 = 83.7%`, `1,815.6/2,000 = 90.8%`(기존 `1,180/2,000 = 59.0%`, `1,298/2,000 = 64.9%`는 drain 포함 분모)
- 신뢰도/한계: arm당 1회 / 같은 호스트에서 앱/DB/k6 공유, pool 20 / gate timeout 1s arm은 악화로 용량 근거 제외
- 참조: [capacity-model](../02-decisions/capacity-model.md) §3 Little's Law(동시 VU = 도착률 × 점유), [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md)

## 한계

- 각 arm 1회, 같은 호스트에서 앱, DB, k6 공유
- 6g도 60s 창 완료 1,815.6/s(90.8%)로 2,000/s 미달, 남은 dropped는 5초 polling VU 점유와 202 전환 구간 DB 대기(drain 포함 1,298/s)
- Grafana 패널은 실제 화면, 현재 arm 직접 캡처

## 추가 검증 결과

- terminal webhook 경로: EXP-153에서 `POLL=0`으로 polling VU 제거, 1,999.7/s
- status polling·worker write DB pool 분리: 측정 0건
- fail-open 202의 503/retry 계약: 측정 0건

## 검증 상태

- 측정: 2×2 2,000/s 60초, arm당 1회, dropped 19,580→11,018, 완료 1,673.8→1,815.6/s(60s 창)
- 계산: dropped 감소 43.7%, offered 120,000 대비 16.3%→9.2%, 완료율 83.7%→90.8%(60s 창); drain 포함 59.0%→64.9%
- 가정: 1차 병목은 k6 VU/메모리와 202 구간 DB 대기 — vusMax 1,404→757~1,114, 앱 CPU 약 60% 유지로 지지
- 설계상 제외: pool 20 / gate timeout 1s arm은 악화로 용량 근거에서 제외
