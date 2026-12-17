# ADR-0215: 결제 준비·SKU pool transaction 분리

- 상태: 채택
- 날짜: 2026-12-17
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [ADR-0213](ADR-0213-refund-preparation-transaction-split.md)
- 관련 결정: [D-303](../../00-governance/decision-log.md)

## 문제

- 주문 결제 제출이 order transaction 안에서 payment 준비를 호출하는 교차 모듈 transaction 구간 1건
- SKU 등록이 catalog transaction 안에서 inventory pool 생성을 호출하는 교차 모듈 transaction 구간 1건

## 결정

1. 주문 결제 제출의 `payments.prepareInitial`을 order transaction 밖으로 이동
   - 준비된 attempt를 order transaction에서 반영, 종료 상태이면 `abandonUnstartedOrder`로 정리
2. SKU 등록의 pool 생성을 `product_inventory_pool_outbox`로 분리
   - `atlas.catalog.inventory-pool-outbox.enabled` 기본 false, false이면 기존 동기 호출 유지(rollback)
   - worker는 `worker-enabled`로 켜고 lease와 지수 backoff로 재시도
   - pool 생성은 멱등 계약이라 중복 처리 0건
3. 신규 table은 `app catalog product_inventory_pool_outbox`로 소유권 기록(V87)

## 한계

- flag true에서 SKU 등록 직후 pool이 없는 구간 존재, worker 지연 시 지표 `atlas.catalog.inventory_pool_outbox.pending`로 관측
