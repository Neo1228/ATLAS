# ADR-0061: 반품 재입고 출처의 실제 출고 shipment 결속

- 상태: Accepted — 구현, 통합 검증 완료
- 날짜: 2026-11-22
- 결정 ID: [D-124](../../00-governance/decision-log.md#d-124)
- 관련 결정: [ADR-0013](ADR-0013-pre-shipment-refund-recording.md)(배송 전 환불), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md)(분할 출고)

## 문제

- `OrderItem` 수량의 복수 shipment·fulfillment location 분할 시
  - 기존 반품 요청의 `(orderItemId, quantity)`: 반품 물리 수량 출처 결정 불가
- 환불 수량의 workflow location 순서 임의 분배 시
  - 실제 출고 location 아닌 다른 location에 재입고 시도
- 같은 SKU 복수 location 할당 주문의 결과
  - 해당 location remote reservation 부족으로 재입고 실패
  - 잘못된 재고 증가 위험

## 결정

1. `order_return_item`의 nullable `shipment_id`: 출처 shipment 보존(V72)
   - HTTP return item: 선택 필드 `shipmentId` 수신
   - 응답: 확정 shipment ID 반환
2. 반품 요청 검증 항목
   - 주문 소유권과 delivered 상태
   - shipment의 주문 소속, `OrderItem` 포함 여부, shipment별 누적 반환량
   - 잔여량: shipment 출고 수량에서 이미 요청, 반품, 환불된 수량 차감
   - 잔여량 초과 시 conflict
3. `shipmentId` 생략 요청 대응
   - 적격 delivered shipment 정확히 1건일 때만 출처 자동 확정
   - 복수 shipment의 같은 요청량 공급 가능 시 conflict 반환
   - Buyer: 같은 `OrderItem`의 다른 shipment 수량을 별도 return 요청으로 제출
   - 동일 idempotency key의 source ID 생략 replay: 최초 확정 출처 일치 재시도로 취급
   - 명시 ID와 기존 출처 불일치: facts 재사용 conflict
4. 확인된 반품 환불 적용
   - `refund_id`로 return item과 source shipment 조회
   - 해당 shipment의 `fulfillment_location_id`, SKU, 수량 기준 workflow 원격 reservation에 재입고 의도 기록
   - 매입 환불 확정 owner-application transaction: 의도와 settlement posting 기록
   - 원격 inventory 호출: commit 뒤 동일 restock idempotency key로 실행
5. 배송 전 직접 환불: 물리 출고 0건으로 기존 workflow allocation 분배 유지
   - local inventory 경로 변경 0건
6. V72 이전 return row: `shipment_id` NULL
   - 단일-location workflow: source location 유일 복원
   - split-location workflow의 출처 부재 기록: location 추정 없이 적용 거절
   - 거절 기록: recovery/operator 검토 대상 유지

## 대안과 trade-off

| 대안 | 결정 |
|---|---|
| workflow location 순서의 환불 수량 greedy 분배 | 거절. 실제 배송 위치와 다른 재고 증가 위험 |
| 모든 클라이언트의 shipment ID 필수 요구 | 거절. single-shipment 기존 요청 하위 호환 훼손 |
| ID 생략 시 shipment 임의 선택 | 거절. 복수 출처 가능 시 정확성 증명 불가 |

## 검증과 한계

- `OrderShipmentIntegrationTest`(2026-11-23 no-cache 실행 5건)
  - HTTP 경로 ambiguous source 거절, 명시 source 성공
  - 동일 shipment 누적 반환 한도, 다른 shipment 반환 검증
- `RemoteReservationCheckoutIntegrationTest`(같은 실행 15건)
  - 검수 후 환불과 실제 원격 restock 요청 검증
- `LocationRestockServiceImplTest`(2건)
  - 여러 location의 item을 지정 reservation에 분할 기록
  - location별 할당량 초과 거절
- [EXP-182](../../03-experiments/EXP-182-post-shipment-split-location-return-e2e.md)(2026-12-09, 실제 location runtime 2개와 PayPal Sandbox 1회, 105건 통과)
  - A 2개와 B 2개로 location별 출고, 배송 완료 뒤 B 출고분 1개와 A 출고분 1개 반품
  - 검수 환불의 restock: 출처 shipment의 location에만 도착(B→B, A→A), 반대편 location의 재고와 restock ledger 불변
  - 재전송, 출처 생략 재전송, 검수 재호출과 동시 3요청: refund와 restock 1회
  - 출고분 잔여 초과, 출처 모호, 배송 전이나 부분 배송 상태의 반품, 출고 뒤 location 취소와 직접 환불, 검수 실패 한도 소모: 409
  - 한계: 금액 한 조합, 한 order item, 장애 주입 제외
- 과거 split-location return row의 출처: migration 복원 불가
  - 해당 기록: 수량·location 추측 자동 수정 0건
