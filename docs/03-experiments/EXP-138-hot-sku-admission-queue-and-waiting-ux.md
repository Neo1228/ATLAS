# EXP-138: 재고 100 핫 SKU를 admission 대기열로 보내면 거절 트랜잭션과 대기 조회 비용이 줄어드는지

- 상태: ✓ 완료
- 날짜: 2026-11-30
- 관련: [#819](https://github.com/Neo1228/ATLAS/issues/819), [ADR-0005](../02-decisions/adr/ADR-0005-seller-sku-inventory-global-admission.md), [ADR-0041](../02-decisions/adr/ADR-0041-bounded-admission-expiry-sweep.md), [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md), [ADR-0083](../02-decisions/adr/ADR-0083-admission-operational-values-and-lock-failure.md), [ADR-0088](../02-decisions/adr/ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md), [ADR-0124](../02-decisions/adr/ADR-0124-hot-sku-admission-queue-and-waiting-ux.md), [EXP-131](EXP-131-hot-sku-order-coordinator-ceiling-baseline.md), [EXP-092](EXP-092-admission-ticket-purge-and-live-ticket-limit.md)

## 문제 한 문장

재고 100인 핫 SKU에 구매자 50,000명이 몰리고 2,000 checkout/s가 도착할 때, admission queue가 없는 일반 상점 경로는 거절될 요청에도 재고·예약 트랜잭션을 만들고, 구매자에게는 기다릴 위치·시간을 주지 않는다. 이 비용과 대기 조회 비용을 수치로 재고, Seller-SKU 범위 hot queue가 줄이는지 확인한다.

## 사전 등록과 가설

측정 전에 고정한다. 수치는 이 문서의 표가 정본이다.

| # | 가설 | 반증 조건(수치) |
|---|---|---|
| H1 | gate가 없으면 재고 100 SKU에 동시 구매자 200명의 장바구니 checkout이 모두 재고·예약 경로를 실행하고, 성공은 정확히 100건, 재고 초과 판매는 0건이다 | 성공이 100건을 넘거나(초과 판매), 거절 시도의 DB 트랜잭션이 시도당 2건 미만이거나, 거절 시도가 `inventory_reservation` 행을 남긴다 |
| H2 | hot gate(K=10)가 있으면 동시에 slot을 쥔 ticket은 10개 이하이고, slot을 얻지 못한 구매자는 주문·예약 행을 만들지 않으며, 시도당 DB 트랜잭션은 gate 없음보다 작다 | 같은 시각 `admission_ticket`의 slot 보유 행이 10개를 넘거나, 대기·거절 구매자가 `buyer_checkout`·`purchase_order`·`inventory_reservation` 행을 만들거나, 시도당 트랜잭션 수가 gate 없음 이상이다 |
| H3 | 50,000 대기 ticket에서 위치 조회(`status='WAITING'`이고 내 sequence보다 작은 행 수)는 기존 FIFO 부분 인덱스 범위 읽기로 끝나고, 공유 버퍼 200개 이하·중앙값 5ms 이하다 | EXPLAIN (ANALYZE, BUFFERS)의 shared hit+read가 1,000을 넘거나 중앙값이 50ms를 넘는다 |
| H4 | TTL 안에 승격될 수 없는 join은 ticket을 만들지 않고 429와 `Retry-After`를 돌려주며, 발급된 대기 ticket의 `estimatedWaitSeconds`는 `ceil(position/K) × TTL`보다 작지 않다 | TTL을 넘는 추정 대기에도 ticket을 발급하거나, 응답 ETA가 위 식보다 작거나, ETA를 확정 시간처럼 표현한다 |

채택 기준: H1·H2가 성립하고 H3가 이 호스트에서 성립하면 hot queue gate를 기본 동작으로 둔다(판매자가 hot으로 표시한 SKU에만). H3가 깨지면 위치 조회를 폴링 응답에서 빼고 `Retry-After`만 남긴다. H2가 깨지면 cart gate를 되돌리고 Campaign 경로만 유지한다.

## 시나리오와 방법

- 시나리오: Seller 1명, SKU 1개(재고 100), 구매자 200명 동시 진입(측정 하네스 상한). 운영 가정은 구매자 50,000명·2,000 checkout/s이며, 이 실험은 그중 동시성·행 비용을 축소 재현한다. 축소한 이유: 단일 호스트에서 50,000 Spring 스레드를 띄울 수 없다.
- H1/H2: 실제 Spring context + PostgreSQL 18.6(Testcontainers)에서 `CartCheckoutService.checkout`을 200 스레드로 동시에 호출한다. `pg_stat_database.xact_commit + xact_rollback` 차이, `buyer_checkout`·`purchase_order`·`inventory_reservation` 행 수, 성공·실패 수를 센다. gate off는 `hot_sku=false`, gate on은 `hot_sku=true`·K=10이다.
- H3: PostgreSQL 18.6에 V1 baseline의 `admission_ticket`·`admission_counter` DDL과 `admission_ticket_fifo_idx`를 만들고 한 Seller-SKU에 WAITING 50,000행을 넣는다. 위치 조회를 sequence 분위(1·1,000·10,000·25,000·50,000번째)에서 `EXPLAIN (ANALYZE, BUFFERS)`로 5회씩 실행해 shared hit+read와 실행 시간 중앙값을 기록한다.
- H4: `joinSellerSkuQueue`가 K=10, TTL 2분, 앞선 대기 수를 바꿔 가며 429/201과 ETA를 돌려주는지 서비스 테스트로 확인한다.
- 측정 잠금: H1/H2/H3 모두 시간 의존 값은 참고로만 쓰고 결론은 건수·버퍼 수로 낸다. 실행 창의 load1과 다른 라벨 스택 유무를 기록한다.

## 결과

측정 조건: Apple M3 Pro, Colima VM 8 vCPU, PostgreSQL 18.6 container. H1/H2는 Spring Boot 전체 context와 Testcontainers에서 구매자 200명·재고 100·K=10·기본 TTL 120초로 gate off/on을 번갈아 3회씩 실행했다. H3는 같은 PostgreSQL 18.6에 `admission_ticket` 50,000 WAITING 행과 `admission_ticket_fifo_idx`를 만들고 위치 질의를 분위마다 5회 실행했다. 실행 창 load1은 8.2~9.5였고 다른 라벨(`tr`) stack이 함께 떠 있었다. 그래서 **시간 값은 결론에 쓰지 않고 건수·행·버퍼만 쓴다.**

### H1·H2: 장바구니 checkout 200건

| 회차 | gate | 성공 | 재고 거절 | `QUEUE_*` 거절 | order DB xact | `buyer_checkout` | `purchase_order` | `inventory_reservation` | 남은 재고 | 동시 slot 최대 |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | off | 100 | 100 | 0 | 552 | 100 | 100 | 100 | 0 | 0 |
| 1 | on | 17 | 0 | 183 | 187 | 17 | 17 | 17 | 83 | 10 |
| 2 | off | 100 | 100 | 0 | 486 | 100 | 100 | 100 | 0 | 0 |
| 2 | on | 19 | 0 | 181 | 129 | 19 | 19 | 19 | 81 | 10 |
| 3 | off | 100 | 100 | 0 | 527 | 100 | 100 | 100 | 0 | 0 |
| 3 | on | 16 | 0 | 184 | 161 | 16 | 16 | 16 | 84 | 10 |
| 4(재측정) | off | 100 | 100 | 0 | 580 | 100 | 100 | 100 | 0 | 0 |
| 4(재측정) | on | 19 | 0 | 181 | 151 | 19 | 19 | 19 | 81 | 10 |

회차 1~3은 다른 라벨(`tr`) stack이 함께 떠 load1 8.2~9.5인 창에서 실행했다. 회차 4는 그 stack이 내려간 뒤 load1 5.46에서 시작해 실행 자체로 8.38까지 올랐고, 같은 조건의 off/on 한 쌍만 다시 쟀다. 판정은 네 회차 모두 같은 방향이고, 시간 값은 어느 회차도 쓰지 않는다.
- gate 없음: 시도당 order DB transaction **2.43~2.90건**(4회 평균 2.68). 성공 100건만 행을 남기고, 거절 100건은 행을 남기지 않지만 재고 행 잠금·예약 시도를 위해 transaction을 썼다.
- gate 있음: 시도당 transaction **0.645~0.935건**(4회 평균 0.785). `QUEUE_*`로 끝난 181~184명은 `buyer_checkout`·`purchase_order`·`inventory_reservation` 행을 **0건** 만들었다.
- 동시에 slot을 쥔 ticket은 세 회차 모두 **정확히 10개**였다. 성공이 16~19건인 것은 실행 중 slot이 반납되며 대기 ticket이 승격됐기 때문이며, K를 넘는 동시 진입은 없었다.
- 모든 회차에서 `available + RESERVED/CLAIMED = 100`이고 초과 판매는 0건이다.

### H3: 50,000 대기 ticket에서 위치 조회

| 앞선 대기 수 | 중앙값(ms) | 최대(ms) | shared buffer(최대) | disk read |
|---:|---:|---:|---:|---:|
| 0 | 0.075 | 0.107 | 3 | 0 |
| 999 | 0.161 | 0.195 | 10 | 0 |
| 9,999 | 1.055 | 1.215 | 64 | 0 |
| 24,999 | 2.271 | 2.450 | 154 | 0 |
| 49,999 | 7.282 | 8.922 | 810 | 0 |

질의 계획은 `Index Only Scan using admission_ticket_fifo_idx`이고 heap fetch는 0이었다. 비용은 앞선 대기 수에 거의 선형이다. 50,000번째 대기자의 위치 조회 한 번이 810 buffer·7.28ms이므로, 50,000명이 1초마다 폴링하면 초당 약 4천만 buffer와 364 CPU-초가 필요하다. 대기 ticket 수를 K로 묶고 `Retry-After`(2~30초)로 폴링을 제한하지 않으면 위치 UX가 성립하지 않는다.

### H4: 대기 계약

- `HotSkuQueueIntegrationTest`에서 재고 100·K=2일 때 5번째 join이 `QUEUE_FULL`과 `Retry-After = TTL`을 받고 ticket 행이 늘지 않았다. K=1에서 두 번째 ticket의 `estimatedWaitSeconds`는 `ceil(1/1) × 120 = 120`이었다.
- 같은 테스트에서 ticket 없는 hot SKU checkout은 429 `QUEUE_REQUIRED`, 대기 ticket은 429 `QUEUE_WAITING`, slot ticket은 200과 주문 1건을 냈다. 재고 0 SKU에서 실패한 checkout 뒤 ticket은 `CHECKOUT_ACTIVE`·slot 보유를 유지했다.

## 해석과 한계

- 가설 판정: H1·H2·H3 모두 반증 조건을 넘지 않아 채택한다. gate는 구매자 시도당 order DB transaction을 약 71%(2.68 → 0.785) 줄이고, 재고 경합에 도달하는 동시 요청을 K=10으로 묶었으며, 대기자에게 주문·예약 행을 만들지 않는다.
- 처리량 개선은 주장하지 않는다. 이 실험은 200명 동시성의 건수·행·버퍼 측정이고, 2,000/s 지속 부하나 end-to-end p95를 재지 않았다. 50,000명 시나리오도 직접 재현하지 않았다.
- gate의 transaction에는 join(멱등 확인·counter 잠금·ticket 삽입)이 포함된다. 순수 checkout만 비교하면 차이는 더 크지만, 구매자 입장의 비용은 표의 값이다.
- Testcontainers 경로는 local inventory pool을 쓴다. location 예약 모드의 거절 비용(ADR-0066: 주문당 5.6~5.9 transaction)과 같은 절대값이 아니다. 비율과 행 수만 이 결정의 근거로 쓴다.
- H3의 표는 합성 50,000행과 같은 DDL·부분 인덱스로 만든 것이며, 실제 운영 표의 bloat·동시 쓰기·VACUUM 상태를 반영하지 않는다. 위치 조회는 읽기 전용이고 `Retry-After`로 호출 빈도를 제한한다는 전제 아래에서만 이 비용이 허용된다.
- 429로 shed된 구매자의 재시도율·이탈·매출 영향은 측정하지 않았다. K/TTL 기본값(50/120초)에서 대기 ticket은 최대 100개이고, 그보다 많은 구매자는 `QUEUE_FULL`을 받는다.
- `estimatedWaitSeconds`는 TTL을 slot 서비스 시간의 상한으로 쓰는 보수적 추정이다. 실제 slot 점유 시간 분포를 측정하지 않았다.
