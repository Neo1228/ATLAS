# ADR-0062: 주문 재고 recovery backlog age 관측

- 상태: Accepted — 구현, 통합 검증 완료
- 날짜: 2026-11-22
- 결정 ID: [D-125](../../00-governance/decision-log.md#d-125)
- 관련 결정: [ADR-0031](ADR-0031-bounded-application-scheduler.md)(bounded scheduler), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md)(order inventory recovery), [ADR-0064](ADR-0064-order-inventory-just-in-time-lease-claims.md)(just-in-time recovery lease)
- 측정: [EXP-056](../../03-experiments/EXP-056-order-inventory-recovery-capacity.md)(backlog 처리량), [EXP-057](../../03-experiments/EXP-057-checkout-recovery-index.md)(checkout recovery access path)

## 문제

예약 workflow, checkout finalization, 원격 환불 재입고: 서로 다른 queue와 retry policy 사용

Poll count와 claimed/processed count, duration만으로 작업 부재와 오래된 due backlog 누적 구분 불가

- finalizer: 매 poll `RESERVATION_PENDING` checkout을 `created_at` 순서로 bounded 조회
- state/order index 부재: checkout 이력 증가 시 전체 scan과 sort 발생
- `CANCEL_PENDING`의 `updated_at`: cancel retry에서도 갱신. 안정적인 취소 대기 age 아님

## 결정

1. 세 recovery stage: 기존 poll, duration, failure metric에 age gauge 추가
   - `atlas.order.inventory.recovery.oldest_due_age_seconds{stage="reservation"|"restock"}`: due `next_attempt_at` 중 가장 오래된 시각 기준
   - `atlas.order.inventory.recovery.oldest_pending_age_seconds{stage="checkout-finalization",state="RESERVATION_PENDING"|"CANCEL_PENDING"}`: checkout reservation intent 생성 시각 또는 최초 cancellation 요청 시각 기준
   - 빈 queue: `0` 보고
   - Gauge: 상태와 시각에 필요한 indexed query만 사용. worker 수와 batch 기본값은 이 측정만으로 조정 배제
2. `BuyerCheckout.cancellation_requested_at`: checkout의 최초 `CANCEL_PENDING` 전이 시에만 설정
   - 같은 상태 재시도와 `updated_at` 변경에도 취소 대기 시작 시각 유지
   - V74: 기존 pending row의 정확한 최초 시각 복원 불가
   - V74 backfill: migration 당시 `updated_at` 근사. `CANCEL_PENDING` timestamp 존재 check constraint 부여
3. V73 index: reservation-pending finalizer scan과 정렬 순서 대응
   - `buyer_checkout_recovery_state_created_idx (state, created_at, checkout_id)`
   - `buyer_checkout_cancel_pending_age_idx (cancellation_requested_at, checkout_id)`: 원격 `CANCEL_PENDING` age query 지원 partial index
4. Worker scheduler pool size, batch size, poll cadence: 변경 배제
   - [EXP-056](../../03-experiments/EXP-056-order-inventory-recovery-capacity.md) matrix: two-location, 3 SKU line, 1,000 workflow success-only backlog
   - 규모: 24-cell synthetic matrix, cell당 1회 실행
   - claim: poll당 상한(batch size) 내 workflow의 just-in-time lease claim
   - 실행 방식: 같은 JVM의 poller object tight-loop 호출
   - 최고 775.00 workflow/s(poller object 32개, batch 50): 합성 1,000 workflow/s 목표 미달
   - 한계: scheduler fixed delay와 실제 multi-replica는 `설계상 제외`(합성 단일 JVM tight-loop). 운영 capacity와 worker sizing 근거 아님

## 대안과 trade-off

- Scrape마다 무제한 `COUNT(*)`를 실행하는 queue-size gauge: backlog 증가 시 observability query 부하. 추가 배제
- `CANCEL_PENDING` age의 `updated_at` 사용: retry가 값을 초기화해 오래된 작업을 숨김. 거절

- 측정 환경: 같은 PostgreSQL host에서 단독 test와 전체 clean check 2회 실행
- access path: warm-up 1회 뒤 `EXPLAIN (ANALYZE, BUFFERS)` 5회 Execution Time median 기록([EXP-057](../../03-experiments/EXP-057-checkout-recovery-index.md))
- V73 index 단독 test: `RESERVATION_PENDING` 조회 4.174에서 0.049 ms
- V73 index 전체 check: 4.367에서 0.056 ms
- V73 감소 배수: 78.0–85.2배
- V74 migration index 선택 취소 age query: 20.163에서 19.114 ms
- 다른 run 같은 query: 20.941에서 18.315 ms(5.2–12.5%)
- 기준: 100,000행 synthetic checkout 로컬 관측. production SLO 아님
- `설계상 제외`: Index write/storage 비용, 반복 분포 · `운영 게이트`: production cancel backlog 비율
- Index 추가 근거 한정: stage-specific metric correctness와 plan. 운영 처리량 주장 배제

## 검증 상태

- worker 증거: `LocationReservationScheduler`, `CheckoutFinalizationScheduler`, `LocationRestockScheduler`(`SchedulingConfigurationTest`가 각 `poll`의 scheduler 배선 검증)
- 정정: `OrderInventoryRecoveryWorkerTest`는 저장소에 없어 인용에서 제거

- V73 index query plan: `측정`(EXP-057, 5회 median, 4.174→0.049 ms)
- V74 cancel age query: `측정`(20.163→19.114 ms, 5.2–12.5%)
- stage gauge 단위 test: `부재`(`BuyerCheckoutTest` 불변식 1건만)
- 전체 check: `측정`(`./gradlew clean check`)
- backlog 처리량 matrix: `측정`(EXP-056, 24-cell, 775 workflow/s)
- index write/storage, 반복 분포, production cancel 비율: `설계상 제외`(로컬 synthetic, 운영 처리량 주장 배제)
