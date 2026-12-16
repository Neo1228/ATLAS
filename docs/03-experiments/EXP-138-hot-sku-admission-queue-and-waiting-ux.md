# EXP-138: 인기 상품 admission 대기열

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2,000 checkout/s assumed; 200 concurrent`, VU `200`, S/P `-`

- 상태: ✓ 완료
- 날짜: 2026-11-30
- 관련:
  - [#819](https://github.com/Neo1228/ATLAS/issues/819)
  - [ADR-0005](../02-decisions/adr/ADR-0005-seller-sku-inventory-global-admission.md), [ADR-0041](../02-decisions/adr/ADR-0041-bounded-admission-expiry-sweep.md)
  - [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md), [ADR-0083](../02-decisions/adr/ADR-0083-admission-operational-values-and-lock-failure.md)
  - [ADR-0088](../02-decisions/adr/ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md), [ADR-0124](../02-decisions/adr/ADR-0124-hot-sku-admission-queue-and-waiting-ux.md)
  - [EXP-131](EXP-131-hot-sku-order-coordinator-ceiling-baseline.md), [EXP-092](EXP-092-admission-tombstone-purge-and-live-ticket.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 2,000 checkout/s assumed; 200 concurrent |
| VU/thread | 200 |
| duration | - |
| dataset | stock 100, K=10 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | 200 concurrent; 2,000/s only assumed |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- H1 / H2 200건 동시성: `측정`(5회, 회차 1~3 오염 window 표기)
- H3 위치 조회: `측정`(합성 50,000행, 앞선 대기 수별 중앙값 / 최대)
- H4 대기 계약: `측정`(`HotSkuQueueIntegrationTest`, K=1 / 2)
- 매출 완료율 / 2,000/s 지속 부하 / shed 구매자 이탈: `설계상 제외`(200명 동시성과 checkout 응답까지가 범위)
- `estimatedWaitSeconds`: `가정`(TTL을 slot 서비스 시간 상한으로 사용, 실제 분포 미반영)

**결론: gate 적용 시 대기자 주문 / 예약 행 0건 / 동시 slot 최대 10(≤K) / 초과 판매 0건; 시도당 transaction 감소는 회차 5에서 반증돼 주장 0건; 위치 조회 50,000번째 810 buffer / 7.28 ms(선형).**

## 문제

- 재고 100인 인기 상품에 구매자 50,000명이 몰리고 2,000 checkout/s가 도착하는 조건
- admission queue가 없는 일반 상점 경로 → 거절될 요청에도 재고, 예약 트랜잭션 생성, 구매자에게 기다릴 위치, 시간 미제공
- 이 비용과 대기 조회 비용을 수치로 재고, Seller-SKU 범위 인기 상품 queue의 감소 효과 확인

## 측정 조건

### 사전 등록과 가설

측정 전에 고정. 수치는 이 문서의 표가 정본

| # | 가설 | 반증 조건(수치) |
|---|---|---|
| H1 | gate 없으면 재고 100 SKU에 200명 동시 checkout, 성공 100건, 초과 0 | 성공 100건 초과, 거절 트랜잭션 2건 미만, 예약 행 잔존 |
| H2 | gate(K=10)면 slot ticket 10개 이하, 미획득 구매자 행 0, 트랜잭션 감소 | slot 10개 초과, 대기, 거절 구매자 행 생성, 트랜잭션 미감소 |
| H3 | 50,000 대기 위치 조회는 부분 인덱스 범위, 버퍼 200개 이하, 중앙값 5ms | shared hit+read 1,000 초과, 중앙값 50ms 초과 |
| H4 | 승격 불가 join은 ticket 미생성, 429, `Retry-After` | TTL 초과 추정에도 발급, ETA가 식보다 작음, 확정 시간 표현 |

- H2 상세: slot을 얻지 못한 구매자는 주문, 예약 행 미생성
- H2 반증 상세: 대기, 거절 구매자가 `buyer_checkout`, `purchase_order`, `inventory_reservation` 행 생성
- H3 위치 조회 정의: `status='WAITING'`이고 내 sequence보다 작은 행 수
- H4 상세: 발급된 대기 ticket의 `estimatedWaitSeconds`는 `ceil(position/K) × TTL` 이상

채택 기준: H1, H2가 성립하고 H3가 이 호스트에서 성립하면 인기 상품 queue gate를 기본 동작으로 설정(판매자가 인기 상품으로 표시한 SKU에만)
H3가 깨지면 위치 조회를 폴링 응답에서 제외하고 `Retry-After`만 유지. H2가 깨지면 cart gate를 되돌리고 Campaign 경로만 유지

### 시나리오와 방법

- 시나리오: Seller 1명, SKU 1개(재고 100), 구매자 200명 동시 진입(측정 하네스 상한)
  - 운영 가정은 구매자 50,000명 / 2,000 checkout/s / 이 실험은 그중 동시성 / 행 비용의 축소 재현
  - 축소 이유: 단일 호스트에서 50,000 Spring 스레드 기동 불가
- H1/H2: 실제 Spring context + PostgreSQL 18.6(Testcontainers)에서 `CartCheckoutService.checkout`을 200 스레드로 동시 호출
  - 집계: `pg_stat_database.xact_commit + xact_rollback` 차이 / `buyer_checkout` / `purchase_order` / `inventory_reservation` 행 수 / 성공 / 실패 수
  - gate off `hot_sku=false`, gate on `hot_sku=true`, K=10
- H3: PostgreSQL 18.6에 V1 baseline의 `admission_ticket`, `admission_counter` DDL과 `admission_ticket_fifo_idx`를 만들고 한 Seller-SKU에 WAITING 50,000행 삽입
  - 위치 조회를 sequence 5개 분위(1 / 1000 / 10000 / 25000 / 50000번째)에서 `EXPLAIN (ANALYZE, BUFFERS)` 5회씩 실행
  - shared hit+read와 실행 시간 중앙값을 기록
- H4: `joinSellerSkuQueue`가 K=10, TTL 2분, 앞선 대기 수를 바꿔 가며 429/201과 ETA를 반환하는지 서비스 테스트로 확인
- 측정 잠금: H1/H2/H3 모두 시간 의존 값은 참고로만 쓰고 결론은 건수, 버퍼 수로 도출
- 실행 window의 load1과 다른 라벨 스택 유무를 기록

## 결과

측정 조건: Apple M3 Pro, Colima VM 8 vCPU, PostgreSQL 18.6 container

- H1/H2: Spring Boot 전체 context와 Testcontainers에서 구매자 200명, 재고 100, K=10, 기본 TTL 120초 구성
- gate off/on을 번갈아 3회씩 실행
- H3: 같은 PostgreSQL 18.6에 `admission_ticket` 50,000 WAITING 행과 `admission_ticket_fifo_idx`를 만들고 위치 질의를 분위마다 5회 실행
- 실행 window load1은 8.2~9.5였고 다른 라벨(`tr`) stack이 함께 가동 중 → **시간 값은 결론 미사용, 건수, 행, 버퍼만 사용.**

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
| 5(분해) | off | 100 | 100 | 0 | 384 | 100 | 100 | 100 | 0 | 0 |
| 5(분해) | on | 18 | 0 | 180 `REQUIRED` + 2 `WAITING` | 433 | 18 | 18 | 18 | 82 | 10 |

- 회차 1~3은 다른 라벨(`tr`) stack이 함께 떠 load1 8.2~9.5인 window에서 실행
- 회차 4는 그 stack이 내려간 뒤 load1 5.46에서 시작해 실행 자체로 8.38까지 상승, 같은 조건의 off/on 한 쌍만 재측정
- 판정은 네 회차 모두 같은 방향이고, 시간 값은 어느 회차도 미사용

- gate 없음: 성공 100건만 행을 남기고, 거절 100건은 행을 남기지 않지만 재고 행 잠금, 예약 시도를 위해 transaction을 사용. `pg_stat_database`의 시도당 transaction은 **1.92~2.90건**으로 회차 변동이 큰 값
- gate 있음: `QUEUE_*`로 끝난 181~184명은 `buyer_checkout`, `purchase_order`, `inventory_reservation` 행을 **0건** 생성
  - 시도당 transaction은 **0.645~2.17건**으로 변동해 baseline보다 작다는 주장 불가
  - 회차 5는 2.17로 baseline 1.92 초과
  - ticket 없는 checkout도 gate 확인을 위해 transaction을 열고 롤백하기 때문
- 동시에 slot을 쥔 ticket은 네 회차 모두 **정확히 10개**. 성공이 16~19건인 것은 실행 중 slot이 반납되며 대기 ticket이 승격됐기 때문이며, K를 넘는 동시 진입은 0건
- 모든 회차에서 `available + RESERVED/CLAIMED = 100`이고 초과 판매 0건
- 회차 5에서 `QUEUE_*`를 나눠 집계
  - join 단계: `QUEUE_FULL` 180건, 대기 ticket 발급 10건(그중 `WAITING` 10건)
  - checkout 단계: ticket이 없는 180명 `QUEUE_REQUIRED`, 아직 승격되지 않은 2명 `QUEUE_WAITING`, 나머지 8명은 실행 중 승격돼 성공 18건에 포함
  - 즉 `QUEUE_FULL`은 join에서 이미 shed된 인원이고, 그들이 checkout을 다시 부르면 `QUEUE_REQUIRED`로 한 번 더 거절
- gate 있음 회차의 `available` 81~84개는 **팔리지 않은 수요가 아니라** 이 실행 window 안에 승격되지 않은 대기 ticket의 몫
- 승격된 구매자의 checkout만 성공으로 셌고, window 이후 승격·구매 완료는 설계상 제외(측정 window는 checkout 응답까지)
- 따라서 매출 완료율은 설계상 제외(성공 건수만 측정, 매출 완료는 범위 밖)

### H3: 50,000 대기 ticket에서 위치 조회

| 앞선 대기 수 | 중앙값(ms) | 최대(ms) | shared buffer(최대) | disk read |
|---:|---:|---:|---:|---:|
| 0 | 0.075 | 0.107 | 3 | 0 |
| 999 | 0.161 | 0.195 | 10 | 0 |
| 9,999 | 1.055 | 1.215 | 64 | 0 |
| 24,999 | 2.271 | 2.450 | 154 | 0 |
| 49,999 | 7.282 | 8.922 | 810 | 0 |

- 질의 계획은 `Index Only Scan using admission_ticket_fifo_idx`, heap fetch 0. 비용은 앞선 대기 수에 거의 선형
- 50,000번째 대기자의 위치 조회 한 번이 810 buffer, 7.28ms
- 50,000명이 1초마다 폴링하면 초당 약 4천만 buffer와 364 CPU-초 소요
- 대기 ticket 수를 K로 묶고 `Retry-After`(2~30초)로 폴링을 제한하지 않으면 위치 UX 성립 불가

### H4: 대기 계약

- `HotSkuQueueIntegrationTest`에서 재고 100, K=2일 때 5번째 join이 `QUEUE_FULL`과 `Retry-After = TTL`을 받고 ticket 행이 증가 0건. K=1에서 두 번째 ticket의 `estimatedWaitSeconds` 값은 `ceil(1/1) × 120 = 120`
- 같은 테스트에서 ticket 없는 인기 상품 checkout은 429 `QUEUE_REQUIRED`, 대기 ticket은 429 `QUEUE_WAITING`, slot ticket은 200과 주문 1건. 재고 0 SKU에서 실패한 checkout 뒤 ticket은 `CHECKOUT_ACTIVE`, slot 보유 유지

## 판단

**H1, H3 유지.**

- H2는 transaction 감소 조항만 회차 5에서 반증(gate 2.17 > baseline 1.92)
- 동시 slot ≤K, 대기자 주문, 예약 행 0은 유지
- 채택 근거는 "재고 경합 동시 도달 K 제한 + 대기자 durable 행 0"으로 한정

## 한계

- H2의 나머지 조항(동시 slot ≤K, 대기자 주문, 예약 행 0)은 모든 회차에서 유지. transaction 감소는 주장 0건
- 처리량, transaction 감소, 매출 완료율은 주장 0건
- 이 실험은 200명 동시성의 건수 / 행 / 버퍼 측정, 2,000/s 지속 부하와 end-to-end p95는 설계상 제외(200명 동시성 범위)
- 50,000명 시나리오도 직접 재현 0건
- gate의 transaction에는 join(멱등 확인, counter 잠금, ticket 삽입)이 포함. 순수 checkout만 비교하면 차이는 더 크지만, 구매자 입장의 비용은 표의 값
- Testcontainers 경로는 local inventory pool 사용
- location 예약 모드의 거절 비용(ADR-0066: 주문당 5.6~5.9 transaction)과 같은 절대값과 무관
- 비율과 행 수만 이 결정의 근거로 사용
- H3의 표는 합성 50,000행과 같은 DDL / 부분 인덱스로 만든 것이며, 실제 운영 표의 bloat / 동시 쓰기 / VACUUM 상태 미반영. 위치 조회는 읽기 전용이고 `Retry-After`로 호출 빈도를 제한한다는 전제 아래에서만 이 비용이 허용
- 429로 shed된 구매자의 재시도율, 이탈, 매출 영향은 설계상 제외(구매자 행동 관측 밖, 근거는 `QUEUE_FULL` 180건·shed 0행). K/TTL 기본값(50/120초)에서 대기 ticket은 최대 100개이고, 그보다 많은 구매자는 `QUEUE_FULL` 수신
- `estimatedWaitSeconds`는 TTL을 slot 서비스 시간의 상한으로 쓰는 보수적 추정. 실제 slot 점유 시간 분포는 가정(TTL 상한 사용, 분포 미반영)
