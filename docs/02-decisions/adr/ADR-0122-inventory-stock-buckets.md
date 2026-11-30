# ADR-0122: 핫 SKU 재고 행은 8개 버킷으로 나누고, 조회는 합계 뷰로 같은 응답을 유지한다

- 상태: Proposed — 프로토타입 측정 대기
- 날짜: 2026-11-30
- 관련: [#803](https://github.com/Neo1228/ATLAS/issues/803), [ADR-0054](ADR-0054-flash-sale-contention-removal.md), [ADR-0066](ADR-0066-redis-admission-gate.md)
- 근거 실험: [EXP-131](../../03-experiments/EXP-131-hot-sku-order-coordinator-ceiling-baseline.md), [EXP-141](../../03-experiments/EXP-141-hot-sku-bucket-split.md)

## 문제

SKU 하나의 `inventory_location_stock` 행은 조건부 UPDATE 하나만 동시에 성립할 수 있다. EXP-131은 이 호스트에서 offered 1,000/s일 때 완료가 772.7/s로 멈추고 p95가 2.7초가 된 것을 측정했다. 2,000/s 요구는 그 한계의 2.6배다. ADR-0054는 "단일 행 상한은 로컬 약 600–900 tps이고, 이 이상은 재고 분할(버킷)이 필요하다"고 남겼다. 이 ADR은 그 남은 후보를 구현하고 측정한다.

## 결정

1. 재고를 `inventory_location_stock_bucket` 8행으로 나눈다(V26). 판매 가능 수량이 버킷 수보다 작으면 한 줄 예약이 조각에 걸리지 않도록 bucket 0에 모은다. PK는 `(fulfillment_location_id, seller_id, sku_id, bucket_no)`이고, 버킷마다 `initial_capacity = available + reserved + claimed`를 CHECK로 강제한다.
2. 예약은 `idempotency key + seller + sku`의 해시로 시작 버킷을 정하고, 그 버킷이 부족하면 다음 버킷으로 넘어가며 **최대 8회**까지만 시도한다. 성공한 버킷 번호를 `inventory_reservation_item.bucket_no`에 남긴다.
3. claim·release·expiry·restore·restock은 item이 가리키는 같은 버킷만 되돌린다. 다른 버킷을 건드리지 않으므로 보존식은 버킷별로 성립하고, 전체 합은 기존과 같다.
4. `/availability`·`findStock`은 `inventory_location_stock`이라는 이름의 **뷰**(버킷 합계)를 읽는다. 응답 형식·값은 바뀌지 않는다. 기존 테이블은 이 뷰로 대체한다.
5. 버킷 수 8은 마이그레이션과 `InventoryReservationRepository.BUCKET_COUNT` 두 곳에 있다. 바꿀 때는 둘을 함께 바꾼다. 새 환경 변수나 설정 키는 만들지 않는다.
6. 버킷 사이 재고를 옮기는 재분배는 하지 않는다. 그래서 한 줄 예약 수량이 버킷 하나의 판매 가능 수량(`capacity/8` 이상일 때)을 넘으면 재고가 남아 있어도 거절될 수 있다(초과 판매는 아니다). 한 버킷이 비면 예약이 다른 버킷을 찾는 것으로 충분하고, 재분배는 쓰기 경합을 다시 만든다.

## 왜 이 방식인가

- 행을 나누면 같은 SKU의 예약이 같은 행 잠금에 줄 서지 않는다. 8개 버킷이면 이론상 행 경합이 8분의 1이 된다.
- 조회를 뷰로 두면 `inventory-location` 밖의 호출자(주문 coordinator, failover 하네스)와 기존 테스트가 같은 SQL과 응답을 그대로 쓴다. 응답 동일성은 무작위 1,000개 재고 상태에서 버킷 합계와 비교하는 테스트로 고정한다.
- 예약이 버킷을 item에 남기므로 반환 경로가 정확히 같은 행을 되돌린다. 반환을 다른 버킷으로 보내면 버킷별 `available+reserved+claimed` 보존식이 깨진다.

## 대안과 선택하지 않은 이유

| 대안 | 판단 |
| --- | --- |
| 위치 서비스 단일 writer가 SKU별 예약을 모아 한 트랜잭션으로 배치 커밋 | #803의 다른 후보. 응답을 commit 뒤에만 보내야 해 대기 시간이 늘고, writer가 단일 장애점이 된다. 이번 PR에서 구현·측정하지 않았다. |
| Redis 선차감(ADR-0066) | 같은 조건에서 1,964/s 대 1,974/s로 구분되지 않았다. Redis가 정본이 될 수 없고 location 호출은 남는다. |
| 재고를 앱 프로세스 메모리에 두기 | 인스턴스가 둘 이상이면 각자 재고를 세므로 초과 판매가 된다. |
| `pg_try_advisory_xact_lock`으로 대기 없이 실패 | 재고가 남아 있어도 같은 SKU 예약을 한 번에 하나만 통과시킨다. 처리량을 늘리지 않는다. |
| 버킷 수를 설정으로 노출 | 운영자가 바꿔야 할 이유가 아직 없다. 마이그레이션과 코드가 같은 수를 공유해야 하므로 상수로 둔다. |

## 영향

- 스키마: 테이블 1개 추가, `inventory_reservation_item.bucket_no` 추가, 기존 `inventory_location_stock` 테이블을 뷰로 대체. V26 한 개.
- API: 경로·응답·오류 code 변화 없음. `/availability`·`findStock`의 값은 버킷 합계로 같다.
- 데이터: 기존 재고는 버킷으로 옮기고, 이미 예약·판매된 수량은 bucket 0에 모은다. 마이그레이션은 옮기기 전후 합계를 비교해 다르면 `RAISE EXCEPTION`으로 멈춘다.
- 쓰기 비용: 예약 1건은 성공 시 UPDATE 1회, 재고가 모자라면 최대 8회의 시도(행이 없으면 잠금 없는 no-op)를 한다.
- 인프라: 추가 없음.

## 검증

- `InventoryReservationIntegrationTest`: 버킷 8행·합계, 시작 버킷이 빈 경우의 대체, 반환이 예약한 버킷으로만 돌아가는지, 예약이 있으면 초기화 거절, 1,000개 무작위 상태에서 뷰=버킷 합계.
- `InventoryStockBucketMigrationTest`: V4에서 멈춰 재고·예약을 심고 V26으로 올려 합계·bucket 0 배치·item 버킷을 확인한다.
- 부하: EXP-141. 채택 기준과 결과는 그 문서에 있다.

## 한계

- 버킷 수 8은 측정으로 고른 값이 아니다. 재고 규모·도달률에 따른 최적값은 측정하지 않는다.
- 버킷별 재고가 고르지 않게 소진되면 대체 탐색이 최대 8행을 읽는다. 재고가 완전히 소진된 뒤의 거절 비용은 버킷당 no-op UPDATE 8회다.
- 위치 서비스가 여러 인스턴스여도 각 인스턴스는 같은 버킷 행을 갱신하므로 정합성은 유지되지만, 인스턴스 간 경합은 버킷 수만큼만 줄어든다.
- 이 결정은 재고 행 경합만 다룬다. 2,000/s에서 주문 쪽 쓰기·CPU가 한계이면 그것은 별도 결정이다(EXP-141의 해석 참고).
