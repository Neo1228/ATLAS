# EXP-149: polling status와 관측 부하

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2,000 req/s`, VU `MAX_VUS 6000`, S/P `P2/S3`

- 상태: ◐ 1차 측정 — 3·4 CPU clean load, 2,000/s 미달
- 날짜: 2026-12-04
- 관련: [#963](https://github.com/Neo1228/ATLAS/issues/963), [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md), [EXP-046](EXP-046-metrics-scrape-full-scan.md), [EXP-106](EXP-106-scheduler-hikari-pool-starvation.md), [EXP-148](EXP-148-hot-sku-cpu-profile.md)

## 목적

- 202 workflow polling의 전체 workflow 조회와 scrape DB 질의가 hot path를 방해하는지 확인
- polling 전용 status 조회, gauge 스냅샷, worker metrics 주기, harness 샘플링 적용 후 2,000/s 재측정

## 변경

- `GET /{workflowId}/status`: workflow header 한 행만 읽는 polling 전용 endpoint, terminal 뒤 locations가 필요할 때만 full GET
- checkout, reservation, restock gauge: scrape마다 DB를 읽지 않고 5초 TTL 스냅샷 사용
- account notification, PayPal webhook retry gauge: 1초 poll마다 3+1 DB 질의 대신 15초마다 갱신
- hot-sku harness: 1Hz actuator, docker stats와 2초 psql sample을 5초로 축소

## 측정

공통: 2×2, 2,000/s, 60s, async 기본, `POLL=1`, `POLL_INTERVAL_MS=5000`, `MAX_VUS=6000`, k6 2 CPU, stock 1,000

| 실행 | 앱 CPU | 시작→끝 load1 | 완료/s (60s 창) | dropped | 202 | 409 | 503 | p95 / p99 | Hikari pending | fail_open | nonterminal | 판정 |
| --- | ---: | --- | ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | --- |
| status·gauge 적용 전 | 3 | 6.69→7.18 | 457.2 | 85,710 | 6,405 | 20,996 | 32 | 11,064.9 / 12,005.8ms | 32 | 5,437 | 612 | clean load, 시스템 실패 |
| status·gauge 적용 후 | 3 | 3.55→10.58 | 1,550.9 | 26,947 | 2,639 | 90,415 | 0 | 1,300.0 / 1,869.2ms | 23 | 1,639 | 0 | clean load, 목표 미달 |
| status·gauge 적용 후 | 4 | 4.35→7.33 | 1,715.4 | 17,078 | 3,174 | 99,732 | 18 | 512.7 / 1,333.0ms | 1 | 2,192 | 0 | clean load, 목표 미달 |

- 계산 기준
  - 완료/s(60s 창) = (202 + 409 + 503) ÷ 60s: 적용 전 `27,433/60 = 457.2`, 3 CPU `93,054/60 = 1,550.9`, 4 CPU `102,924/60 = 1,715.4`
  - 기존 표 값 279.0 / 1,464.2 / 1,710.5는 종료 배출을 포함한 분모(약 98.3s / 63.6s / 60.2s)를 사용, 60s 창 값으로 교체
  - 완료율(60s 창) = 완료/s ÷ 2,000 offered: `457.2/2,000 = 22.9%`, `1,550.9/2,000 = 77.5%`, `1,715.4/2,000 = 85.8%`

## 기존 GUI 캡처

현재 status/gauge 변경 런은 harness에 Grafana가 없어 새 캡처가 없다. 아래는 status endpoint 적용 전 같은 hot path를 본 기존 캡처다. 현재 수치의 직접 증거가 아니라 어떤 패널을 봐야 하는지 보여 주는 참고 자료다.

- async 2,000/s 기준 화면: HTTP RPS 2,000, 409 우세, Hikari pending 0, gate rejected
- bulkhead 80 진단 화면: 2,000/s 구간의 503 spike와 Hikari pending/active 25
- polling 진단 화면: Hikari active 약 25, gate admitted/fail_open/rejected

![async 2,000/s 기준](evidence/pr-999/gui-async-2k.png)

![bulkhead 80 진단](evidence/pr-999/gui-bulk80-2k.png)

![polling 진단](evidence/pr-999/gui-diag-admitted.png)

## 해석

- status 조회와 gauge 캐시로 완료율 457.2/s→1,550.9~1,715.4/s(60s 창; drain 포함 279/s→1,464~1,710/s), p99 12.0s→1.3~1.9s
- 3 CPU 앱 CPU 252% 포화, 4 CPU도 2,000/s 미달, Hikari pending 최대 1로 병목은 DB pool이 아니라 앱 CPU와 gate fail-open
- stock 1,000에서 409 다수는 정상, 202 3,174건이 admitted 1,000을 넘고 2,181건 FAILED인 fail-open 증폭이 문제
- dropped 17,078은 k6 VU/CPU 한계. 5초 polling은 admitted 1,000건 × 5초 = 5,000 VU·초(60초 평균 83.3 VU)로, `MAX_VUS=6000`은 누적 점유가 아니라 동시 VU 상한

## 용량 가정

- 프로필: `P2` / `S3`; 실제 조건은 2,000/s / 60초 / stock 1,000 / `POLL_INTERVAL_MS=5000`, app 3 또는 4 CPU, k6 2 CPU, `MAX_VUS=6000`
- 실제 노드: `P2`의 app 4 CPU/2GiB / PG 2 CPU/2GiB와 같은 VM 공유 구성; `PRE_VUS=600` 대신 `MAX_VUS=6000` 사용
- 실측: status / gauge 적용 후 3 CPU 1,550.9/s / p99 1,869.2 ms, 4 CPU 1,715.4/s / p99 1,333.0 ms(60s 창; drain 포함 1,464.2 / 1,710.5); dropped 26,947 / 17,078로 2,000/s 미달
- VU 점유 = `submits/s × p95 + 202/s × POLL_INTERVAL`; submits/s는 offered 2,000/s, p95는 초 단위 submit 요청 지연, 202/s는 202 응답 수 ÷ 60s, 202 1건당 5초 점유 가정

| 조건 | submits/s × p95 | 202/s × 5s | VU 점유 | `MAX_VUS=6000` 대비 |
| --- | ---: | ---: | ---: | --- |
| 적용 전 | `2,000 × 11.0649 = 22,129.8` | `106.75 × 5 = 533.8` | 22,663.6 | 초과 |
| 3 CPU | `2,000 × 1.300 = 2,600.0` | `43.98 × 5 = 219.9` | 2,819.9 | 이하 |
| 4 CPU | `2,000 × 0.5127 = 1,025.4` | `52.90 × 5 = 264.5` | 1,289.9 | 이하 |

- 해석: 적용 전 VU 점유 22,663.6이 상한을 크게 넘어 dropped 85,710과 방향이 일치. 3·4 CPU는 점유가 6,000 이하인데도 dropped가 남아 VU 상한이 아닌 k6 2 CPU와 호스트가 잔여 한계
- 산정: 기존 `ceil(min(1,000, 2,000×5)÷2)+100=600` VU 추정은 교체; admitted 1,000건의 5초 polling은 5,000 VU·초(60초 평균 83.3 VU)이며, `MAX_VUS=6000`은 submit p95 점유까지 포함한 동시 VU 상한
- 신뢰도: 측정(조건별 1회); 누락 가정: k6 / PG / 앱이 같은 호스트 공유, 202 3,174건 > admitted 1,000건인 fail-open 증폭의 원인 분리
- 상세: [capacity-claim-register#exp-149](../02-decisions/capacity-claim-register.md#5-문서별-등록)

## 한계

- 각 조건 1회 측정, 4 CPU도 같은 호스트에서 k6, PostgreSQL, 앱 공유
- gauge 캐시 5초 TTL로 dashboard 값 최대 5초 지연
- Grafana 화면 캡처 없음, 수치는 harness `report.json`, `summary-*.json`, `load-before/after.txt`에서 확인

## 다음

1. fail-open이 admitted 상한을 넘겨 202를 만드는 경로 분리, gate unavailable을 202가 아니라 503/retry로 전환하거나 admitted 예산 별도 보존
2. checkout 요청 스레드의 원격 reservation fan-out과 finalizer head-of-line 분리
3. 대량 polling이 필요하면 개별 GET 대신 batch status 계약 검토
