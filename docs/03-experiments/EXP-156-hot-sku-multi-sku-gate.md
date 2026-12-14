# EXP-156: 다중 SKU admission gate 부하

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2,000/s`, VU `max 3,000/6,000`, S/P `S3/P2`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 상태: ✓ 완료, 네 기준 미달. 다중 SKU는 완료 기준만 통과
- 날짜: 2026-12-07
- 관련:
  - [#1082](https://github.com/Neo1228/ATLAS/issues/1082)
  - [EXP-145](EXP-145-hot-sku-precheck-2000-baseline.md), [EXP-131](EXP-131-hot-sku-order-coordinator-ceiling-baseline.md)
  - [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md), [ADR-0122](../02-decisions/adr/ADR-0122-inventory-stock-buckets.md)

**결론: 총 재고 1,000을 SKU 10개로 나누면 완료는 1,916.5/s로 기준을 넘지만 dropped 4.2%, p95 495.4 ms, p99 2,862.1 ms로 네 기준 중 세 개가 미달한다. SKU 분산은 단일 행 tail을 줄였지만(p95 1,545.3 → 495.4 ms) 완료 개선은 2.9%로 사전 기준 10%에 못 미친다.**

## 문제

4a hot SKU admission gate는 SKU 1개, 1,000/s 조건만 측정됐다. SKU를 여러 개로 나누면 재고 행 경합이 줄어 2,000/s 기준을 통과하는지, 아니면 앱 CPU가 계속 한계인지 확인한다.

## 채택 기준 (측정 전 고정)

| 지표 | 기준 |
|---|---|
| 완료 | ≥ 1,900/s |
| dropped | ≤ 1% |
| p95 | ≤ 300 ms |
| p99 | ≤ 1 s |
| 재고 보존 | `available+reserved+claimed=1,000`, 초과 판매 0 |
| 오류 | Hikari timeout 0, nonterminal 0 |

- SKU 10개 조건이 SKU 1개 팔보다 완료가 10% 이상 높지 않으면 "SKU 분산만으로 개선" 주장 배제
- 두 조건 모두 precheck gate, 총 재고 1,000 고정

## 측정 조건

- 하네스: `load-tests/run-hot-sku-coordinator.sh`에 `SKUS` 매개변수 추가
  - SKU 1개: `SKUS=1 STOCK=1000`
  - SKU 10개: `SKUS=10 STOCK=100`
- 공통: `RATES=2000 DURATION=60s GATE=precheck GENERATORS=2 POLL=0`
  - `ATLAS_ORDER_INVENTORY_RESERVATION_ASYNC_SUBMIT=false`: 201/409 측정 창 직접 집계
  - k6 120,000회 제공, 1,000회 예약, 나머지 409
- 스택: 앱 1대 3 CPU/2g, 위치 1대 1 CPU/1g, 주문 DB 2 CPU/2g, 위치 DB 1 CPU/1g, k6 2대 각 1 CPU/3g
- 측정 잠금 `measure-lock.sh` 아래 순차 실행. 두 조건 사이 45초 대기
- 관측: k6 summary, 컨테이너 CPU, Hikari, 두 DB wait event, 실행 전후 재고 불변식
- 실행 명령

```sh
POLL=0 PRE_VUS= MAX_VUS=3000 K6_MEM_LIMIT=3g GENERATORS=2 \
ATLAS_ORDER_INVENTORY_RESERVATION_ASYNC_SUBMIT=false \
SKUS=1 RATES=2000 DURATION=60s STOCK=1000 GATE=precheck \
  bash load-tests/run-hot-sku-coordinator.sh

POLL=0 PRE_VUS= MAX_VUS=3000 K6_MEM_LIMIT=3g GENERATORS=2 \
ATLAS_ORDER_INVENTORY_RESERVATION_ASYNC_SUBMIT=false \
SKUS=10 RATES=2000 DURATION=60s STOCK=100 GATE=precheck \
  bash load-tests/run-hot-sku-coordinator.sh
```

## 결과

### paired window

- SKU 1개: 시작/끝 load1 3.13 → 4.96
- SKU 10개: 시작/끝 load1 2.96 → 4.40
- 다른 `atlasexp` 스택: 두 실행 모두 0건

| SKU | 완료/s | dropped | p95 ms | p99 ms | 앱 CPU% 평균/최대 | 주문 DB CPU% 평균/최대 | 위치 CPU% 평균/최대 |
|---|---:|---:|---:|---:|---:|---:|---:|
| 1개(각 1,000) | 1,862.6 | 6.9% | 1,545.3 | 4,813.8 | 148.3/299.8 | 34.3/50.5 | 9.0/19.0 |
| 10개(각 100) | 1,916.5 | 4.2% | 495.4 | 2,862.1 | 100.2/237.1 | 26.7/36.4 | 6.3/15.9 |

- dropped = dropped / (완료 + dropped)
- 완료 개선 = 1,916.5 / 1,862.6 - 1 = 2.9%
- 재고 불변식: 두 조건 모두 `available=0`, `reserved=1,000`, `claimed=0`, `capacityConserved=true`, `notOversold=true`
  - SKU 10개: 각 재고 100, 합계 1,000이므로 모든 SKU 상한 사용
- workflow: 두 조건 모두 `RESERVED=1,000`, `nonterminal=0`, Hikari timeout 0
- 앱 오류 4줄: Prometheus scrape `atlas.paypal.webhook.retry.oldest_pending_age` gauge NPE 1회와 stack line, 주문 경로 오류 0

### VU 상한 민감도

k6 `MAX_VUS=3000` 조건은 p99가 VU 상한에 가까워 dropped가 클라이언트 VU 부족의 함수일 수 있다. 같은 SKU 10개 조건에서 `MAX_VUS=6000 PRE_VUS=1000 K6_MEM_LIMIT=6g`로 한 번 더 측정했다.

| SKU | 완료/s | dropped | p95 ms | p99 ms | 앱 CPU% 평균/최대 | 위치 CPU% 평균/최대 | 시작/끝 load1 |
|---|---:|---:|---:|---:|---:|---:|---|
| 10개, VU 6,000 | 1,906.6 | 4.7% | 1,640.5 | 4,780.9 | 182.9/303.6 | 25.6/64.8 | 3.57 → 7.68 |

- 완료 1,906.6/s 유지, p95/p99 악화, 앱 CPU 최대 303.6%로 3코어 한도 도달
- VU 상한만의 문제 아님: VU 증가에도 완료 외 세 지표 개선 0

## 판단

- SKU 10개: 완료 1,916.5/s로 완료 기준만 통과, dropped 4.2%, p95 495.4 ms, p99 2,862.1 ms로 세 기준 미달
- SKU 분산 효과: tail 단축(p95 1,545.3 → 495.4 ms), 완료 개선 2.9%로 사전 기준 10% 미달, "SKU 분산만으로 2,000/s 해결" 주장 배제
- 다음 한계: 재고 행 아님; 주문 DB CPU 최대 50.5%, 위치 CPU 최대 19.0%, VU 6,000 조건 앱 CPU 303.6%로 앱 한계 후보
- 4a gate: 옵트인 유지, 다중 SKU 조건에서도 기본 적용 근거 0

## 한계

- 조건당 n=1, 신뢰구간 미산출, paired 실행이나 load1 3.13→4.96, 2.96→4.40 변동
- async submit off 조건, 운영 기본 async submit 202 경로·지연은 표에서 제외
- precheck gate만 측정, Redis gate 다중 SKU 재측정 제외
- k6 `MAX_VUS=3000` paired 팔: p99가 VU 상한 근접, dropped는 클라이언트 큐 함수, VU 6,000 민감도 조건 별도 기록
- 앱 CPU 5초 표본은 최대값만 기록, p95/p99 구간 GC·스레드 대기는 JFR 미분해
- 실제 네트워크 지연 아닌 Docker bridge 구간 측정
- 첫 시도는 셸 `POLL=1` 환경 변수로 poll 모드 활성, 측정 창 오염; `POLL=0` 명시한 위 결과만 사용

## 검증 상태

- 완료 1,916.5/s: `측정`
- dropped 4.2%, p95 495.4 ms, p99 2,862.1 ms: `측정`
- 재고 불변식: `측정`(두 조건 통과)
- SKU 분산 10% 개선: `측정`(2.9%, 미달)
- 앱 CPU 3코어 포화: `추가 검증`(VU 6,000 팔에서 303.6% 관측, paired 조건은 237.1%)
- JFR 원인 귀속: `추가 검증`
