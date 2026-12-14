# ADR-0149: Refund claim 보조 분리

- 상태: 채택
- 날짜: 2026-12-08
- 관련:
  - [#1128](https://github.com/Neo1228/ATLAS/issues/1128)
  - [ADR-0116](ADR-0116-settlement-ledger-order.md)

## 맥락

`OrderRefundServiceImpl` 814줄은 환불 예약·확정, claim 거절 보상, provider adjustment, 확정 원장 반영을 함께 담고 있었다. 각 영역은 독립 변경 이유가 있다.

## 결정

- `ClaimRejectedRefund` private static nested
  - claim 거절 보상 예약, 재시도, 상태 조회
- `ProviderAdjustment` private static nested
  - provider adjustment 반영, reversal credit-back, dispute hold
- `RefundLedger` private static nested
  - 확정 환불의 재고, 원장, refund summary 반영
- `Errors` private static nested
  - 환불 공통 예외 생성
- `OrderRefundServiceImpl`은 공개 API, 환불 예약·확정, 반품 검수, idempotency를 소유
- transaction, idempotency key, ledger 순서 변경 0건

## 결과

- `OrderRefundServiceImpl`: 814 -> 1,006줄(중첩 포함)
- top-level helper 0건
- `ClaimRejectedRefund`/`ProviderAdjustment`/`RefundLedger`/`Errors` nested
- 공개 API, 환불 상태, settlement 순서, claim 보상 계약 변경 0건
- 기존 `atlas-order` tests 92건 통과

## 대안

| 대안 | 판정 |
|---|---|
| top-level helper | ADR-0150 위반, 814줄 유지보다 응집도 이득 미미 |
| nested class | 채택. 변경 이유는 nested 경계로 분리하고 파일은 owner가 소유 |
| refund 전체를 별도 module로 | transaction, payment, settlement 결합, module 경계 이득 0 |
| public interface | 구현 교체 요구 0, 계약만 증가 |

## 검증

- `./gradlew :atlas-order:test`
- `./gradlew :atlas-order:checkstyleMain :atlas-order:checkstyleTest`
- claim compensation, provider adjustment, refund ledger tests
- 한계: 성능 측정 아님, 구조 분리

## Nested 책임표

| nested | 입력 | 부수 효과 | transaction |
|---|---|---|---|
| `ClaimRejectedRefund` | checkoutId, actor | claim 보상 환불 예약·재시도 | 기존 `TransactionTemplate` |
| `ProviderAdjustment` | adjustmentId | provider adjustment, credit-back, dispute hold | 기존 `TransactionTemplate` |
| `RefundLedger` | RefundRecord | 재고, settlement, refund summary | 호출자 transaction |
| `Errors` | code, message | 공통 예외 생성 | 미해당 |

- nested class는 `OrderRefundServiceImpl`의 dependency 그대로 사용
- provider HTTP 호출 위치는 변경 0건
- ledger 순서: inventory intent → settlement → refund summary
- claim 보상은 재고 restore 0건; PAID 주문만 기존 restock 경로
- location cancellation은 `RefundItemLocation`을 `RefundLedger`에서 조회

## 실패 경로

| 실패 | 담당 | 결과 |
|---|---|---|
| claim 보상 payment FAILED | `ClaimRejectedRefund` | 새 key 재시도 |
| provider adjustment 다중 seller | `ProviderAdjustment` | `MULTI_SELLER_CAPTURE` review |
| provider adjustment 주문 미해당 | `ProviderAdjustment` | `OWNER_ORDER_MISSING` review |
| remote restock 미구성 | `RefundLedger` | conflict, 확정 중단 |
| return shipment 수량 초과 | `RefundLedger` | conflict |
| cancellation location 불일치 | `RefundLedger` | conflict |

- 실패 시 transaction rollback과 기존 error code 유지
- review 전환은 돈을 움직이지 않는 경로

## 구조 검증

- `OrderRefundStructureTest`
  - nested class 4개
  - 모두 private static
  - 이름 고정
- `ModuleBoundaryTest`
  - service.impl top-level non-ServiceImpl 0건
  - artificial suffix 0건
- `OrderRefundProviderAdjustmentTest`
  - credit-back posting
  - multi-seller review
- `OrderRefundServiceImplLocationCancellationTest`
  - exact location restock

## Refund lifecycle

| 단계 | 현재 상태 | 다음 상태 | owner |
|---|---|---|---|
| 요청 | NONE | RESERVED | `OrderRefundServiceImpl` |
| provider refund | RESERVED | PENDING/COMPLETED/FAILED | `OrderRefundServiceImpl` |
| provider FAILED | RESERVED | FAILED | `OrderRefundServiceImpl` |
| provider COMPLETED | PENDING | COMPLETED | `RefundLedger` |
| claim rejected | checkout `INVENTORY_CLAIM_PENDING` | refund RESERVED | `ClaimRejectedRefund` |
| claim compensation retry | FAILED | RESERVED | `ClaimRejectedRefund` |
| provider credit-back | POSTING | POSTED | `ProviderAdjustment` |
| provider multi-seller | POSTING | review | `ProviderAdjustment` |
| refund summary | partial | full | `RefundLedger` |

## Idempotency

| key | 소유 | 재사용 조건 |
|---|---|---|
| seller refund key | `OrderRefundServiceImpl` | 같은 seller/order/items |
| claim rejected key | `ClaimRejectedRefund` | checkout별 |
| claim rejected retry key | `ClaimRejectedRefund` | 시도 번호 |
| provider refund key | `OrderRefundServiceImpl` | refundId |
| provider adjustment id | `ProviderAdjustment` | adjustmentId |
| location restock key | `RefundLedger` | refundId |

- 같은 key의 다른 facts는 CONFLICT
- FAILED refund는 새 key, 새 payment operation 사용
- provider adjustment는 adjustmentId가 idempotency key
- restock key는 refundId 단위

## API 영향

- `POST /api/sellers/{sellerId}/orders/{orderId}/refunds`
- `POST /api/sellers/{sellerId}/orders/{orderId}/cancellations`
- `POST /api/sellers/{sellerId}/returns/{returnId}/...`
- `POST /api/internal/order-inventory/claim-compensations/...`
- `POST /api/internal/settlements/provider-adjustments/{id}/...`
- 응답 DTO, status code, error code 변경 0건

## 데이터 영향

| 데이터 | 변경 |
|---|---|
| order_refund_request | 기존 |
| order_refund_request_item | 기존 |
| order_inventory_restock | 기존 |
| settlement journal | 기존 |
| payment_refund_operation | 기존 |
| domain_audit_event | 기존 |

- migration 추가 0건
- column 추가 0건
- backfill 0건
- transaction isolation 변경 0건

## 배포

1. 코드 배포
2. `atlas-order` tests
3. `atlas-application` ModuleBoundary
4. refund/claim/provider metric 확인
5. 문제 시 이전 jar로 rollback

- nested class는 public API가 아니므로 외부 호출자 영향 0건
- provider endpoint 변경 0건
- lock/lease key 변경 0건

## 테스트 명령

```sh
./gradlew :atlas-order:test \
  --tests '*OrderRefundServiceImplTest' \
  --tests '*OrderRefundServiceImplLocationCancellationTest' \
  --tests '*OrderRefundProviderAdjustmentTest' \
  --tests '*OrderRefundStructureTest'
```

- `OrderRefundServiceImplTest`: replay, claim 보상, 검수 환불
- `OrderRefundServiceImplLocationCancellationTest`: exact location restock
- `OrderRefundProviderAdjustmentTest`: credit-back, multi-seller review
- `OrderRefundStructureTest`: nested private static, 이름 고정
- `ModuleBoundaryTest`: top-level helper, artificial suffix

## 한계

- 성능 측정 아님, 구조 리팩터링
- provider HTTP 동작 변경 0건
- 새 transaction/lock 추가 0건
- migration 0건
- 공개 API 변경 0건
- nested class는 단위 테스트에서 직접 접근하지 않고 owner public API로 검증
- provider sandbox e2e는 EXP-132/ADR-0116 범위

## 결과 요약

| 항목 | 이전 | 이후 |
|---|---|---|
| top-level service.impl helper | 0 | 0 |
| nested collaborator | 0 | 4 |
| 공개 API | 유지 | 유지 |
| transaction 순서 | 유지 | 유지 |
| ledger 순서 | 유지 | 유지 |
| migration | 0 | 0 |
| 테스트 | 기존 | +4 구조/조정 |

- 이 리팩터링은 기능 변경 미해당
- 다음 변경은 claim/provider/ledger 각각의 단위 테스트 분리

- nested class는 owner 파일 밖으로 추출 0건

- nested class는 owner의 dependency 직접 주입
- top-level helper 금지 규칙은 ModuleBoundaryTest 강제
- 이 문서는 구조 결정만 기록하며 성능 수치 주장 0건

- nested 구조 검증은 owner public API test와 ModuleBoundaryTest를 함께 쓴다.
