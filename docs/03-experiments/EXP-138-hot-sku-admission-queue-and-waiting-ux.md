# EXP-138: 재고 100 핫 SKU를 admission 대기열로 보내면 거절 트랜잭션과 대기 조회 비용이 줄어드는지

- 상태: ◐ 진행 중 (측정 전 사전 등록)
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

(측정 후 채움)

## 해석과 한계

(측정 후 채움)
