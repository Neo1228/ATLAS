# ADR-0017: Seller fulfillment locations

- 상태: 승인
- 결정: D-072
- 추적: [Issue #157](https://github.com/Neo1228/ATLAS/issues/157), [PR #158](https://github.com/Neo1228/ATLAS/pull/158), [요구사항 FR-011](../../01-requirements/requirements-index.md)

## 배경

Seller SKU 재고와 예약은 이미 존재. Seller별 fulfillment location 추가. 기존 예약의 결제와 해제 결과, 재고 보존 대상. 한 번의 구매 흐름 안에서 결정적 선택도 요건.

## 결정

1. **Location 소유.** Seller의 location 소유; location은 안정적인 code/name, 0 이상 integer priority, active flag 보유; code는 Seller 안에서 고유; DEFAULT location 삭제 불가.
2. **주문 단위 선택.** 각 Seller PurchaseOrder는 모든 SKU와 수량을 충족하는 active location 하나 선택; 순서는 priority 오름차순, 동률은 UUID 오름차순; child order마다 location 상이 허용, 한 주문의 여러 location 분할 불가; Campaign 단일 SKU 주문도 같은 정책 적용.
3. **적격 location 부재.** 적격 location 부재 시 Buyer checkout 전체 rollback. Reorder는 모든 line의 적격 location 확인만, 재고 예약 미실시. Checkout은 원자적 재검증.
4. **V16 backfill.** V16은 기존 Seller 재고를 Seller별 DEFAULT location으로 매핑; 과거 위치 이력 부재로 분할과 추정 배제; location 없는 pool, reservation, adjustment, order도 DEFAULT 귀속; 새 SKU 초기 재고는 DEFAULT 편입.
5. **저장 위치 사용.** 선택한 location은 reservation과 PurchaseOrder에 저장; 결제 claim/release, 만료, 취소, return restock은 저장 위치 사용, 재선택 배제.
6. **Transfer.** 같은 Seller/SKU 사이 transfer는 available 수량만 이동. 두 location의 capacity/available을 원자적으로 변경하고 보존식 유지. Append-only audit와 변경은 한 transaction. 같은 idempotency key/facts는 replay, 다른 facts는 conflict.
7. **2단계 잠금 키 전환.** Transfer는 기존 2단계 잠금 키 전환 적용. 호환 release는 legacy delimiter key와 encoded key를 순서대로 취득. 이후 release에서 pre-bridge 인스턴스 전체 drain 후 legacy key 제거. zero-downtime rollout 중 멱등성 동기화 유지, 1단계 delimiter alias 경합 잔존.
8. **Counter 표현 범위.** location별 pool counter는 기존 `integer` 범위 유지. Seller-SKU 합산 조회는 location 간 overflow 방지를 위해 64-bit 표현. location별 capacity 상한 변경과 무관.
9. **모듈 소유권.** Inventory는 location, pool, reservation, transfer 소유; Order는 PurchaseOrder 소유; 모듈 간 연동은 공개 API 한정; PostgreSQL transaction/locking이 무결성 책임.

## 근거와 대안

이 결정은 기존 상거래 기능 확장과 함께 location별 보유량, 주문 경로 명시. 재시도에도 결정적 결과 제공. PostgreSQL 단일 system of record와 기존 modular monolith transaction 경계 유지.

- Routing: active location 중 priority ASC, UUID ASC 순서로 한 곳 선택
- `DEFAULT` migration mapping은 기존 재고 보존 시스템 sentinel이며 주소와 무관
- SellerOrder: location 간 분할 부재
- Location 비활성화 허용, deletion과 stock reassignment 정책은 Q-002에서 결정
- Routing key 제외 조건: Address와 distance, carrier와 channel
- 적용 전제는 추가 source data와 정책 결정

Shopify 사례는 명시적 priority와 reservation 경계 근거.

- [Flexible Order Routing](https://shopify.engineering/creating-a-flexible-order-routing-system-with-shopify-functions): merchant의 location priority 관리 사례
- Implicit DB order 대신 명시적 priority를 둔 근거
- [Inventory Reservations](https://shopify.engineering/scaling-inventory-reservations): reservation transaction boundary와 lock, connection 지표 검토 사례
- MySQL/Redis/`SKIP LOCKED`/Wasm 구현: 채택 제외

## 결과와 한계

적격 location 판정 기준은 order line 전체. Aggregate Seller-SKU 재고만으로 Reorder 가능성 미판정.

- Global seller lock과 location 분할: 미추가
- Address와 geography, carrier와 channel inventory, 자동 최적화 정책: Q-002에서 미결
- PostgreSQL Testcontainers 통합 테스트: concurrent same-key/same-facts replay의 단일 이동과 동일 결과 확인
- changed-facts 경합의 단일 이동, conflict, capacity 보존: 같은 테스트에서 확인
