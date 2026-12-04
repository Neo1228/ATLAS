# EXP-150: hot-sku 5초 polling의 k6 메모리·VU 한계

- 상태: ◐ 1차 측정 — 3g→6g 개선, 2,000/s 완료 미달
- 날짜: 2026-12-04
- 관련: [#963](https://github.com/Neo1228/ATLAS/issues/963), [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md), [EXP-149](EXP-149-status-polling-and-observability-overhead.md)

## 목적

- 5초 polling 2,000/s에서 앱 CPU·Hikari·gate가 실제 병목인지, k6 VU/메모리가 병목인지 GUI로 분리
- k6 메모리 상한을 3g에서 6g로 올렸을 때 dropped·p95 변화 확인

## 조건

- 2×2 2,000/s, 60s, `POLL=1`, `POLL_INTERVAL_MS=5000`, `MAX_VUS=6000`, `GATE=redis`, app 3 CPU, Hikari 10, stock 1,000
- Grafana는 같은 Docker network의 Prometheus 2s scrape, 공식 image renderer로 panel 캡처

## 결과

| arm | k6 메모리 | iterations | dropped | 완료/s | p95 | p99 | 202 | 409 | 503 | Hikari pending max |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| baseline | 3g | 100,428 | 19,580 | 1,180 | 1,963.5ms | 3,206.9ms | 1,826 | 96,714 | 31 | 21 |
| memory | 6g | 108,936 | 11,018 | 1,298 | 461.0~547.1ms | 2,644.0~3,060.8ms | 1,209 | 107,714 | 13 | 0 |

- baseline은 k6 `vusMax` 1,404, 6g는 757~1,114였지만 dropped가 19,580→11,018로 줄고 p95가 1.96s→0.46~0.55s로 개선됐다.
- 앱 CPU는 두 arm 모두 약 60%였고, baseline Hikari pending 21은 6g arm에서 0이었다. 5초 polling의 1차 병목은 앱 CPU가 아니라 k6 VU/메모리와 202 처리 구간의 DB 대기였다.
- pool 20 arm과 gate command timeout 1s arm은 각각 p95 32~33s, 24~26s로 악화돼 용량 근거에서 제외했다. pool 확대와 timeout 연장은 해결책이 아니다.
- stock 1,000에서 409가 대부분인 것은 정상이다. 202는 admitted 1,000을 조금 넘었고, fail-open 증폭은 baseline에서 관측됐다.

## GUI 캡처

- baseline Hikari: pending 21, active/max 10
- 6g Hikari: pending 0, max 10
- 3g/6g RPS: 2,000 req/s plateau, 202는 초반 200/s, 이후 409 우세

![baseline Hikari](evidence/pr-XXXX/hot-sku-baseline-hikari.png)

![6g Hikari](evidence/pr-XXXX/hot-sku-mem6-hikari.png)

![baseline RPS](evidence/pr-XXXX/hot-sku-baseline-rps.png)

![6g RPS](evidence/pr-XXXX/hot-sku-mem6-rps.png)

## 변경

- hot-sku runner: `POLL=1`이고 `K6_MEM_LIMIT`이 없으면 `6g` 기본
- 3g 기본은 VU를 약 1,400에서 막아 5초 polling에서 dropped를 키운다

## 한계

- 각 arm 1회, 같은 호스트에서 앱·DB·k6 공유
- 6g도 완료 1,298/s로 2,000/s 미달. 남은 dropped는 5초 polling마다 VU를 점유하는 구조와 202 전환 구간의 DB 대기다
- Grafana 패널은 실제 화면이며, 현재 arm의 직접 캡처다

## 다음

1. batch status 또는 terminal webhook으로 202당 VU 점유 제거
2. status polling과 worker write의 DB pool 분리
3. fail-open 202를 503/retry로 바꾸는 계약 검토
