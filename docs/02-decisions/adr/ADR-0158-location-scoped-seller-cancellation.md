# ADR-0158: 위치별 출고 전 부분 취소

- 상태: Accepted
- 날짜: 2026-12-08
- 관련 결정: [ADR-0061](ADR-0061-return-restock-source-shipment.md), [ADR-0059](ADR-0059-independent-inventory-location-service.md), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md), [ADR-0153](ADR-0153-service-layer-dependency-contract.md)
- 추적: [Issue #1163](https://github.com/Neo1228/ATLAS/issues/1163)

## 문제

| 항목 | 현재 |
|---|---|
| split location 주문 | 판매자가 특정 location 수량만 취소할 API 부재 |
| 기존 환불 | workflow location 순서로 재고를 greedy 배분 |
| 정확한 복원 | 실제 판매 location과 다른 곳 재고 복원 가능 |
| API | 전액 주문 취소만 존재 |
| 재시도 | location 정보의 환불 요청 미저장 |

## 결정

- 출고 전 seller cancellation API 추가
- 요청 단위: order item과 fulfillment location
- location별 할당량과 기존 취소 수량 검증
- refund item location 저장
- 환불 확정 시 지정 location만 재입고
- 기존 refund, return, settlement, payment 경로 재사용
- split location이 아닌 주문도 같은 API 사용 허용
- API는 기존 seller ownership과 Idempotency-Key 규칙 준수

## API

```http
POST /api/sellers/{sellerId}/orders/{orderId}/cancellations
Idempotency-Key: cancel-20261208-1
Content-Type: application/json

{"items":[{"orderItemId":"...","quantity":1,"fulfillmentLocationId":"..."}]}
```

| 필드 | 필수 | 규칙 |
|---|---|---|
| sellerId | 예 | 주문 seller와 일치 |
| orderId | 예 | PAID 주문 |
| Idempotency-Key | 예 | 주문 범위 1~128자 |
| orderItemId | 예 | 주문 항목 |
| quantity | 예 | 1 이상, location 잔여량 이하 |
| fulfillmentLocationId | 예 | workflow 할당 location |

## Validation

| 검증 | 거절 조건 |
|---|---|
| 요청 | null, 빈 items, 0 이하 수량, 중복 orderItemId |
| 소유권 | 다른 seller의 주문 |
| 상태 | PAID가 아닌 주문 |
| fulfillment | SHIPPED, DELIVERED, PARTIALLY_SHIPPED |
| location | workflow에 없는 location |
| 할당량 | location allocation 초과 |
| 기존 취소 | 같은 item,location의 non-FAILED 취소 수량 합 초과 |
| idempotency | 같은 key, 다른 item, quantity, location |
| 원격 재고 | restock service 미구성, workflow state CLAIMED 아님 |

- 기존 환불 수량 검증은 completed refund와 open return claim 함께 확인
- location 검증은 non-FAILED cancellation row 포함
- 실패한 취소 row는 재시도를 위해 location 수량에서 제외

## Transaction

| 단계 | 작업 |
|---|---|
| 1 | order refund advisory lock |
| 2 | order row lock |
| 3 | seller, state, fulfillment 검증 |
| 4 | workflow location allocation 검증 |
| 5 | refund request와 item 저장 |
| 6 | settlement refund reservation |
| 7 | payment refund operation 준비 |
| 8 | provider 응답 반영 |
| 9 | 확정 시 location restock stage |
| 10 | commit 뒤 restock dispatch |

- provider 호출은 DB transaction 밖
- refund request와 location row는 같은 transaction
- restock intent와 확정 refund도 같은 transaction
- restock remote call은 commit 뒤 dispatch와 recovery worker 실행

## Restock

| 조건 | 동작 |
|---|---|
| return item 존재 | return shipment source location 사용 |
| cancellation location 존재 | `stageAtLocations`로 지정 location만 사용 |
| 일반 refund | 기존 `stage` greedy 배분 |
| local inventory | `restoreClaimed` 사용 |
| remote restock 불가 | conflict, refund 확정 중단 |
| workflow state 불일치 | conflict, 재입고 추정 0건 |

- `order_refund_request_item.fulfillment_location_id`가 location 정본
- 한 주문의 복수 cancellation은 item,location별 수량 합 검증
- 동일 SKU가 복수 location에 걸쳐 있어도 location row별 분리

## Idempotency

| 상황 | 결과 |
|---|---|
| 같은 key, 같은 facts | 기존 refund 반환, 새 payment 작업 0건 |
| 같은 key, 다른 quantity | CONFLICT |
| 같은 key, 다른 location | CONFLICT |
| 같은 key, 다른 seller | CONFLICT |
| FAILED refund 재시도 | 새 key, 새 payment operation |

## 대안과 trade-off

| 대안 | 판단 |
|---|---|
| 기존 refund의 greedy restock 유지 | 실제 location과 다른 재고 복원 위험 |
| 주문 전체 취소만 허용 | 부분 취소 요구 미충족 |
| location을 request body가 아닌 shipment에서 추정 | 출고 전에는 shipment 부재 |
| 새 재고 서비스 API 추가 | 기존 `stageAtLocations`로 충분 |
| cancellation 전용 refund table | 기존 refund item 확장보다 중복 큼 |
| location column nullable | 기존 refund·return row 호환 |

## 결과

- 판매자는 split location 주문의 특정 location 수량만 취소 허용
- 재고는 실제 판매 location에 복원
- 기존 refund, return, settlement, payment API 의미 유지
- location column은 nullable이므로 기존 데이터 migration 부담 0건
- reservation workflow state와 restock availability는 기존 조건 유지

## 실패 행렬

| 실패 | 응답 | 재시도 |
|---|---|---|
| seller 불일치 | CONFLICT | 다른 seller로 재시도 금지 |
| 주문 미결제 | CONFLICT | 결제 후 재시도 |
| fulfillment SHIPPED | CONFLICT | 반품·환불 경로 사용 |
| location 미할당 | CONFLICT | 올바른 location 선택 |
| allocation 초과 | CONFLICT | 수량 조정 |
| 동일 key 다른 facts | CONFLICT | 새 key |
| provider refund PENDING | 200, PENDING | 같은 key polling/reconcile |
| provider refund UNKNOWN | 200, UNKNOWN | 같은 key recovery |
| provider refund FAILED | 200, FAILED | 새 key, 새 operation |
| remote restock 미구성 | CONFLICT | 설정 또는 수동 검토 |
| restock dispatch 실패 | 200, refund 유지 | recovery worker |

## 배포 순서

| 단계 | 작업 |
|---|---|
| 1 | V38 migration 배포 |
| 2 | 새 API를 feature flag 없이 배포 |
| 3 | seller client가 location을 명시하도록 전환 |
| 4 | 기존 refund 경로 유지 |
| 5 | cancellation metric과 restock NEEDS_REVIEW 확인 |
| 6 | 문제 시 endpoint 호출 중단, column은 유지 |

## 관측

| 신호 | 의미 |
|---|---|
| `order_refund_request` row | 취소 refund 기록 |
| `order_refund_request_item.fulfillment_location_id` | 지정 location |
| `order_inventory_restock` row | location별 재입고 의도 |
| `order_inventory_restock.restock_state` | PENDING, COMPLETED, NEEDS_REVIEW |
| settlement refund journal | 환불 균형 |
| provider refund operation | PayPal refund 상태 |

- location별 재입고 실패는 자동 수량 추정 없이 NEEDS_REVIEW 상태
- allocation 변경 뒤 과거 cancellation row 재해석 금지

## 예시

| 요청 | 결과 |
|---|---|
| item 3개 중 1개, location A | 200, PARTIALLY_RECORDED |
| item 3개 중 3개, location A | 200, FULLY_RECORDED |
| item 3개 중 4개, location A | 409, allocation 초과 |
| 같은 key, 같은 facts | 200, 기존 refund |
| 같은 key, location B | 409, different refund facts |
| location A 2개와 location B 1개를 순차 취소 | 각 location row, 총 3개 |
| shipment 시작 뒤 | 409, fulfillment 상태 거절 |

## 데이터와 보존

| 데이터 | 위치 | 보존 |
|---|---|---|
| cancellation refund | `order_refund_request` | 기존 refund와 동일 |
| location 수량 | `order_refund_request_item` | refund row와 동일 |
| 재입고 의도 | `order_inventory_restock` | 완료·검토 상태 유지 |
| provider refund | payment refund operation | 기존 복구 계약 |
| 감사 | `domain_audit_event` | 기존 감사 정책 |

- location column은 nullable, 기존 row backfill 0건
- cancellation row 삭제 금지, refund와 restock 추적 근거
- PII, recipient, provider credential 저장 0건
- location ID는 내부 식별자, API 응답 미노출

## 보안

| 항목 | 기준 |
|---|---|
| 인증 | seller JWT, seller ownership |
| idempotency | 주문 범위 key, 다른 facts conflict |
| 입력 | UUID, 양의 수량, location 필수 |
| 권한 | buyer는 cancellation API 호출 불가 |
| 금액 | 서버가 order item snapshot으로 계산 |
| location 위조 | workflow allocation 검증 |
| 감사 | refund와 restock row |
| rate limit | 기존 seller write 경로와 동일 |

## 검증 matrix

| 계층 | 검증 |
|---|---|
| DTO | null item, 0 수량, location 누락 |
| service | 소유권, 상태, allocation, replay |
| repository | location insert, find, reserved sum |
| HTTP | 200, 409, replay |
| integration | local stock 복원, remote restock stage |
| regression | 기존 refund·return |
| migration | V38 column·index |
| build | checkstyle, ModuleBoundaryTest, full check |

## 운영 시나리오

| 시나리오 | 처리 |
|---|---|
| location A 2개 취소 | refund row 1개, location A 수량 2 |
| location A 2개 뒤 B 1개 취소 | refund row 2개, location별 분리 |
| 같은 key 재전송 | 기존 refund, provider 호출 0건 추가 |
| provider PENDING | 같은 key polling, 재입고 미확정 |
| provider FAILED | new key, 새 provider operation |
| restock NEEDS_REVIEW | 자동 보정 없이 운영자 검토 |
| shipment 시작 | 취소 거절, 반품 경로 |
| seller suspension | 기존 operator refund 경로 |

## 결정 근거

| 근거 | 내용 |
|---|---|
| 정확성 | 실제 판매 location에 재고 복원 |
| 호환성 | 기존 refund table과 payment 경로 재사용 |
| 최소 변경 | nullable column 1개와 기존 `stageAtLocations` 사용 |
| 검증 | allocation, 기존 취소, workflow state |
| 관측 | refund와 restock row가 location 추적 |
| 실패 | provider와 restock 각각 기존 recovery 계약 |
| 비용 | 추가 외부 호출 0건, 기존 refund 호출 재사용 |
| 한계 | 출고 전과 split-location fixture 범위, 출고 이후는 반품 검수 환불 경로([ADR-0061](ADR-0061-return-restock-source-shipment.md), [EXP-182](../../03-experiments/EXP-182-post-shipment-split-location-return-e2e.md)) |

## 요청 검증 예시

| 요청 | 예상 |
|---|---|
| item 1, 수량 1, location A | 허용 |
| item 1, 수량 0 | 400 |
| item 1, 수량 1, location null | 400 |
| item 1 중복 2회 | 400 |
| item 1, 수량 6, allocation 5 | 409 |
| item 1, location 미할당 | 409 |
| 주문 fulfillment SHIPPED | 409 |
| 같은 key, location B | 409 |
| 같은 key, 같은 location, 같은 수량 | 200 replay |

## 데이터 흐름

| 단계 | 저장소 | 값 |
|---|---|---|
| 요청 | request DTO | item, quantity, location |
| 예약 | order_refund_request | refundId, amount, key |
| location | order_refund_request_item | orderItemId, quantity, location |
| 확정 | settlement journal | refund amount |
| 재입고 | order_inventory_restock | location, reservation, quantity |
| 원격 | location service | idempotent restock key |
| 복구 | restock recovery | PENDING, NEEDS_REVIEW |

## Test fixture

| fixture | 조건 |
|---|---|
| split | location A 3, location B 2 |
| single | location A 5 |
| local | workflow null, order location |
| provider | COMPLETED, PENDING, UNKNOWN, FAILED |
| restock | mock stageAtLocations |
| replay | 같은 key, 같은 facts |
| conflict | 같은 key, 다른 facts |
| shipped | fulfillment SHIPPED |

## Migration

| 항목 | 내용 |
|---|---|
| version | V38 |
| column | `order_refund_request_item.fulfillment_location_id uuid` |
| index | `(refund_id, fulfillment_location_id)` |
| backfill | 0건 |
| default | null |
| 기존 row | 기존 refund 의미 유지 |
| rollback | column 미사용, 데이터 보존 |

## Metric

| 이름 | 의미 |
|---|---|
| cancellation refund count | 주문별 취소 수 |
| location count | 취소 location 수 |
| restock NEEDS_REVIEW | 재입고 검토 |
| provider refund status | PENDING, UNKNOWN, FAILED |
| settlement refund amount | 환불 원장 금액 |

## 호환성

| 경로 | 영향 |
|---|---|
| 기존 refund API | column null, 동작 변화 0건 |
| return refund | location row 0건, shipment source 사용 |
| settlement | refund amount 동일 |
| payment | refund operation 동일 |
| inventory local | restoreClaimed 경로 유지 |
| inventory remote | stageAtLocations 선택 경로 추가 |
| operator refund | 기존 경로 유지 |
| client | 새 endpoint opt-in |

## 오류 코드

| code | HTTP | 의미 |
|---|---|---|
| INVALID_REQUEST | 400 | item, 수량, location |
| CONFLICT | 409 | 상태, allocation, key facts |
| ORDER_NOT_FOUND | 404 | 주문 0건 |
| PAYMENT_PROVIDER_UNAVAILABLE | 503 | provider 일시 실패 |

## Terminology

| 용어 | 의미 |
|---|---|
| cancellation | 출고 전 seller 부분 취소 |
| refund | 기존 order refund 요청 |
| allocation | workflow location별 판매 수량 |
| restock | location 재고 복원 의도 |
| replay | 같은 Idempotency-Key 재전송 |
| location row | `order_refund_request_item`의 location |

## Scope

| 포함 | 제외 |
|---|---|
| 출고 전 부분 취소 | 출고 뒤 취소 |
| seller API | buyer API |
| split location | location 재배치 |
| refund 재사용 | 별도 송금 |
| local stock | operator 보정 |
| V38 migration | UI console |

## 한계

| 한계 | 내용 |
|---|---|
| 출고 전 | shipment 시작 뒤 cancellation 미지원, [EXP-182](../../03-experiments/EXP-182-post-shipment-split-location-return-e2e.md)에서 실제 스택 409 확인 |
| location | allocation snapshot 기준, 이후 재배치 미반영 |
| 동시성 | 같은 주문 refund lock으로 직렬화 |
| 운영 | remote restock failure는 기존 recovery queue가 처리 |
| UI | seller client는 API를 직접 호출 |
| migration | V38 column add, backfill 0건 |
| test | local 통합 test와 service unit test. split-location remote는 [EXP-177](../../03-experiments/EXP-177-split-location-remote-e2e.md)이 실제 location 2개와 PayPal Sandbox로 1회 검증 |
| 성능 | cancellation은 기존 refund와 같은 provider·ledger 비용 |

## 검증

| test | 확인 |
|---|---|
| `OrderRefundServiceImplLocationCancellationTest` | location 저장, allocation 초과, 다른 location, replay, exact restock |
| `OrderRefundLifecycleIntegrationTest` | HTTP 취소, 재고 복원, replay |
| `ModuleBoundaryTest` | order 계층 경계 |
| [EXP-177](../../03-experiments/EXP-177-split-location-remote-e2e.md) | 실제 location 2개, 실제 PayPal Sandbox: 분할 예약, location A 취소, restock A 한정, replay, 충돌과 초과 409, 전량 환불 합계 |
| [EXP-182](../../03-experiments/EXP-182-post-shipment-split-location-return-e2e.md) | 실제 스택: 출고가 시작된 뒤와 배송 완료 뒤 location 취소와 직접 환불 409, 재고, refund, restock 불변 |
| `./gradlew check` | 전체 compile·test |
| migration | V38 column·index |

## Rollback

| 방법 | 결과 |
|---|---|
| API 미사용 | 기존 refund 경로만 사용 |
| V38 column | nullable, 기존 row 영향 0건 |
| code rollback | location column 미사용, 기존 환불 동작 |
| data rollback | cancellation refund row 보존, 재입고 추적 유지 |

## 후속

| 항목 | 기준 |
|---|---|
| split-location integration | 완료: [EXP-177](../../03-experiments/EXP-177-split-location-remote-e2e.md), 출고 이후 remote 반품 경로는 [EXP-182](../../03-experiments/EXP-182-post-shipment-split-location-return-e2e.md) |
| shipment 이후 partial cancel | provider refund와 shipment state 계약 |
| operator cancellation | seller suspension 경로와 audit |
| UI | seller console의 location 선택 |
| metric | location cancellation count, restock failure |
