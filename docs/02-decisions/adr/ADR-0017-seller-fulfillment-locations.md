# ADR-0017: Seller fulfillment locations

- 상태: 승인
- 결정: D-072
- 추적: [Issue #157](https://github.com/Neo1228/ATLAS/issues/157), [PR #158](https://github.com/Neo1228/ATLAS/pull/158), [요구사항 FR-011](../../01-requirements/requirements-index.md)

## 배경

Seller SKU 재고와 예약은 이미 있다. Seller별 fulfillment location을 더한다. 기존 예약의 결제와 해제 결과, 재고는 보존해야 한다. 한 번의 구매 흐름 안에서 결정적 선택도 필요하다.

## 결정

1. **Location 소유.** Seller는 location을 소유한다. location은 안정적인 code/name, 0 이상 integer priority, active flag를 갖는다.
   code는 Seller 안에서 고유하다. DEFAULT location 삭제는 허용하지 않는다.
2. **주문 단위 선택.** 각 Seller PurchaseOrder는 모든 SKU와 수량을 충족하는 active location 하나를 고른다. 순서는 priority 오름차순, 동률은 UUID 오름차순이다.
   child order마다 location은 달라도 되지만, 한 주문을 여러 location으로 나누지 않는다. Campaign 단일 SKU 주문도 같은 정책을 쓴다.
3. **적격 location 부재.** 적격 location이 없으면 Buyer checkout 전체를 rollback한다. Reorder는 모든 line의 적격 location을 확인만 하고 재고를 예약하지 않는다. Checkout은 원자적으로 다시 검증한다.
4. **V16 backfill.** V16은 기존 Seller 재고를 Seller별 DEFAULT location으로 매핑한다. 과거 위치 이력이 없으므로 분할하거나 추정하지 않는다.
   location 없는 pool, reservation, adjustment, order도 DEFAULT에 귀속한다. 새 SKU 초기 재고는 DEFAULT로 들어간다.
5. **저장 위치 사용.** 선택한 location은 reservation과 PurchaseOrder에 저장한다. 결제 claim/release, 만료, 취소, return restock은 저장된 위치를 쓰며 다시 선택하지 않는다.
6. **Transfer.** 같은 Seller/SKU 사이 transfer는 available 수량만 옮긴다. 두 location의 capacity/available을 원자적으로 바꾸고 보존식을 지킨다.
   Append-only audit와 변경은 한 transaction이다. 같은 idempotency key/facts는 replay, 다른 facts는 conflict다.
7. **2단계 잠금 키 전환.** Transfer는 기존 2단계 잠금 키 전환을 따른다. 호환 release는 legacy delimiter key와 encoded key를 순서대로 얻는다.
   이후 release에서 pre-bridge 인스턴스가 모두 drain된 뒤 legacy key를 지운다. zero-downtime rollout 중 멱등성 동기화를 유지하되, 1단계에는 delimiter alias 경합이 남는다.
8. **Counter 표현 범위.** location별 pool counter는 기존 `integer` 범위를 유지한다. Seller-SKU 합산 조회는 location 간 overflow 방지를 위해 64-bit로 표현한다. location별 capacity 상한 변경은 아니다.
9. **모듈 소유권.** Inventory는 location, pool, reservation, transfer를 소유한다. Order는 PurchaseOrder를 소유한다. 모듈은 공개 API로만 연동한다. PostgreSQL transaction/locking이 무결성을 책임진다.

## 근거와 대안

이 결정은 기존 상거래 기능을 넓히면서 location별 보유량과 주문 경로를 명시한다. 재시도에도 결정적 결과를 준다. PostgreSQL 단일 system of record와 기존 modular monolith의 transaction 경계를 유지한다.

- Routing: active location 중 priority ASC, UUID ASC 순서로 한 곳을 고른다. `DEFAULT` migration mapping은 기존 재고를 보존하는 시스템 sentinel이며 주소를 뜻하지 않는다
- SellerOrder: location 간 분할 없음. Location 비활성화는 허용하며 deletion과 stock reassignment 정책은 Q-002에서 정한다
- Routing key 제외 조건: Address와 distance, carrier와 channel. 적용에는 추가 source data와 정책 결정이 필요하다

Shopify 사례는 명시적 priority와 reservation 경계의 근거다.

- [Flexible Order Routing](https://shopify.engineering/creating-a-flexible-order-routing-system-with-shopify-functions): merchant가 location priority를 관리하는 사례. Implicit DB order 대신 명시적 priority를 둔 근거다
- [Inventory Reservations](https://shopify.engineering/scaling-inventory-reservations): reservation transaction boundary와 lock, connection 지표를 살핀 사례다
- MySQL/Redis/`SKIP LOCKED`/Wasm 구현: 채택 제외

## 결과와 한계

적격 location 판정은 order line 전체를 기준으로 한다. Aggregate Seller-SKU 재고만으로 Reorder 가능성을 판정하지 않는다.

- Global seller lock과 location 분할: 미추가
- Address와 geography, carrier와 channel inventory, 자동 최적화 정책: Q-002에서 미결
- PostgreSQL Testcontainers 통합 테스트: concurrent same-key/same-facts replay의 단일 이동과 동일 결과 확인
- changed-facts 경합의 단일 이동, conflict, capacity 보존: 같은 테스트에서 확인
