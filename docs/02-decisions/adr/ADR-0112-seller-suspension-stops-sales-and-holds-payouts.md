# ADR-0112: 정지 Seller의 판매·송금 차단

- 상태: Accepted — 에이전트 결정
  - 사용자 승인: `운영 게이트`(사용자 승인 후 배포)
- 날짜: 2026-11-28
- 관련 결정 2건
  - [ADR-0102](ADR-0102-account-notification-outbox-and-audit-stream.md): `domain_audit_event`
  - [ADR-0105](ADR-0105-audit-table-append-only-guards.md): 감사 테이블 추가 전용
- 근거: 이슈 [#740](https://github.com/Neo1228/ATLAS/issues/740), 회귀 시험 `OrderRefundLifecycleIntegrationTest.suspendedSellerStopsSellingAndOperatorRefundsPaidOrderThroughSellerRefundPath`

## 문제

- 변경 범위: 운영자 정지(`suspendAccount`)와 본인 폐쇄(`closeAccount`)는 `user_account.status`를 `DISABLED`로 변경, refresh 세션과 MFA challenge만 폐기
- 미열람 모듈: catalog와 admission, order는 계정 상태 미열람(main `f00412d3` `git grep`)
- 결과 3건
  1. 정지 Seller 상품의 계속 checkout과 결제, 회귀 시험 main 실패("정지 뒤 checkout이 예외 없이 성공")
  2. `PAID` 주문 취소·환불 경로가 Seller JWT 필요 경로뿐, 정지 Seller는 로그인 불가 → 구매자와 운영자 모두 환불 수단 0건
  3. 지급 승인은 `requireActiveRecipient`가 계정 `ACTIVE` 확인으로 차단, 승인된 지급을 PayPal로 보내는 worker는 계정 재확인 0건 → 승인 뒤 정지 Seller에도 송금

## 결정

1. **판정 단일화**: `AccountService.isSellerAccountDisabled(sellerId)`가 `seller_account` 연결 계정의 `status = 'DISABLED'` 확인
   - 범위: 정지와 폐쇄가 같은 값이라 둘 다 적용
   - 유일성: `seller_account.seller_id` unique, Seller 하나에 계정 하나
   - 예외: 연결 계정 없는 Seller는 차단 미적용(정지할 계정 부재)
2. **catalog 포트와 application 연결**
   - 의존: catalog는 account에 비의존(`ModuleBoundaryTest`)
   - 포트: `com.atlas.catalog.service.SellerAccountStanding`
   - 구현: application의 `AccountSellerAccountStanding`, 1번 판정 사용
   - 배치 이유: 판매 경로(admission, order)가 모두 catalog 의존
   - 선례: `order.service.LocationClient`를 application이 구현하는 형태와 동일
3. **판매 차단 위치: 서버 checkout**
   - `SellerSkuServiceImpl.findOrderableSellerSkus`: 정지·폐쇄 Seller에 `PRODUCT_NOT_ORDERABLE`(HTTP 409)
     - 적용 경로: 장바구니 checkout과 재주문, 입장권 주문, 캠페인 개설, 입장
   - `CheckoutPaymentServiceImpl.submit`: 정지 전 생성 `RESERVED` checkout의 결제 제출을 `CONFLICT`로 거절
     - 상태: 무변경, 예약은 checkout 만료 sweep이 해제
   - 미차단: 상품 조회와 장바구니 담기, 돈 미이동, 정본 판정은 checkout과 결제 제출
4. **운영자 환불: Seller 환불 경로 재사용**
   - 엔드포인트: `POST /api/internal/accounts/{accountId}/sellers/{sellerId}/orders/{orderId}/refund`(Idempotency-Key 헤더)
   - 조회: `GET .../orders`
   - 보안: 계정 정지 API와 같은 체인(`/api/internal/accounts/**`, HTTP Basic, `ACCOUNT_SUSPENSION_OPERATOR`)
   - 스위치: 같은 프로퍼티 `atlas.account.suspension.operator.enabled`
   - 연결 계정 없는 Seller: 404
   - 수량 결정: `OrderRefundService.refundForDisabledSeller`가 남은 수량 전부를 서버에서 결정
   - 재사용 단계: `reserveRefund`(멱등 key 잠금과 수량, 출고 검사, PSP 환불 준비, 정산 예약)와 송금 단계
   - 같은 key 재시도: 처음 예약 품목 재사용, Seller 활성 시 `CONFLICT`
   - 활성 Seller 주문: Seller 환불 경로 담당
   - 감사: 운영자 식별자를 예약과 같은 트랜잭션에서 `domain_audit_event`에 `ORDER_REFUND_BY_OPERATOR`로 1회 기록
     - payload: `refund_id` `order_id` `seller_id` `amount_won`만, 자유 텍스트와 key 제외(V9 규약)
5. **지급 보류: 송금 직전, 계약 하나**
   - 메커니즘: settlement의 `PayoutHoldCheck`(`Optional<String> holdReason(sellerId)`, 사유 `[A-Za-z0-9_-]{1,64}` 코드)
   - worker: `PayoutDispatchScheduler`가 PayPal 배치 최초 생성 전 등록 판정 전체 조회
     - 사유 1건 이상: PayPal 미호출, outbox `PENDING` 지연, 사유를 `last_error_code`에 기록
   - 이 PR 구현: 계정 정지 보류(코드 `SELLER_ACCOUNT_DISABLED`, 1번 판정); 기존 `SellerAccountPayoutHold`, 현재 `PayoutHolds`
   - 확장: 다른 보류 사유(예: 분쟁 `OPEN_DISPUTE`)는 worker 수정 없이 구현 빈 추가(제공자 기원 환불과 분쟁 작업 #741 합의)
   - 지급 상태: 무변경
   - 해제: 다음 시도에서 송금
   - 계속 차단: 시도와 나이 한도(기본 8회, 29일) 초과 시 기존 만료 경로가 `NEEDS_REVIEW`로 이관
     - 운영자 처리: 기존 requeue나 취소
   - [ADR-0118](ADR-0118-payout-hold-does-not-consume-dispatch-attempts.md) 변경: 보류도 시도로 세어 약 151초 만에 한도 도달
     - 현행: 보류는 시도 미사용, PayPal 전달 전 지급 나이 한도는 60일 `MAX_HOLD_AGE`
6. **마이그레이션 0건**
   - V17 미사용, 기존 `user_account.status`와 `seller_account`, `domain_audit_event`만 사용

## 대안과 기각 이유

| 대안 | 판정 | 이유 |
|---|---|---|
| `seller.status` 열 추가(리뷰 보고서 제안) | ✗ 기각 | 같은 사실의 두 곳 저장, 세 경로가 두 열을 함께 변경해야 하고 어긋나면 판정 분기 |
| catalog가 `seller_account`와 `user_account`를 직접 SQL 조회 | ✗ 기각 | 두 테이블은 account 모듈 전용(main에서 다른 모듈 사용처 0건), 테이블 소유 흐려짐 |
| catalog → account Gradle 의존 추가 | ✗ 기각 | catalog 허용 의존은 inventory뿐(`ModuleBoundaryTest`), 포트 하나로 같은 일 수행 |
| `order_refund_request`에 감사 trigger 추가 | ✗ 기각 | Seller 환불도 같은 표에 쓰므로 Seller 환불까지 운영자 행위로 기록 |
| 운영자 환불 전용 감사 표 추가(V17) | ✗ 기각 | `record_domain_audit_event()` 재작성 필요, 같은 함수 변경 마이그레이션과 병합 순서에 따라 매핑 소실 |
| worker가 정지 Seller 지급을 즉시 `NEEDS_REVIEW`로 | ✗ 기각 | `markProviderNeedsReview`는 외부 시도 지급만 수용, `APPROVED` 호출은 예외로 재시도 |
| 수동 지급 승인(`PayoutManualOperatorService.approve`)도 차단 | ✗ 기각 | 운영자 판단 경로이며 감사 기록, 차단 시 계정 재개 없이 남은 정산금 지급 불가 |
| 미출고 주문 자동 환불 SLA | ✗ 범위 밖 | 계정 정지와 무관하게 모든 Seller 적용 정책이라 별도 결정 필요, 재검토 조건에 기재 |

## 결과

- 정지·폐쇄 직후: 새 checkout과 결제 제출 409 거절
  - 이미 결제 제출한 checkout(`PAYMENT_PENDING`): 그대로 매입, 그 주문은 4의 운영자 환불로 반환
- 판정 질의 횟수: checkout과 결제 제출은 Seller마다 1회, 운영자 환불 1회, 지급 송금은 첫 시도마다 2회(지급 조회와 판정)
- 성능: `설계상 제외`(정합성·차단 동작 검증 한정)
- 경쟁 window: 판정과 동작 사이 정지 커밋 미차단
  - window 크기: 한 요청 또는 한 worker 시도
  - 그 사이 결제 완료 주문: 운영자 환불 담당
- 출고 시작 주문: `fulfillment`가 `UNFULFILLED`나 `IN_PROGRESS`가 아닌 주문, 기존 규칙("Refunds not allowed after shipment begins")으로 거절
  - 미종결 이유: 반품 경로가 Seller 수령과 검수를 요구, 정지 Seller에서는 진행 불가

## 검증 상태

- `측정`: 회귀 시험 `OrderRefundLifecycleIntegrationTest` 통과
- `계산`: 판정 질의 횟수 checkout / 결제 제출 1회, 운영자 환불 1회, 지급 송금 2회
- `가정`: 경쟁 window는 한 요청 또는 한 worker 시도 크기
- `설계상 제외`: 성능 측정, 출고 시작 주문의 반품 경로
- `운영 게이트`: 사용자 승인 전 배포 차단

## 롤백

- 코드 복구만, 스키마 변경 0건
- 기존 `ORDER_REFUND_BY_OPERATOR` 감사 행: 추가 전용이라 미삭제
- 환불 행과 정산 분개: Seller 환불과 같은 형태라 되돌린 코드에서도 그대로 조회

## 재검토 조건

- 정지 Seller의 출고 시작 주문 환불 요청 1건 이상 접수: 운영자 반품 수령과 환불 경로 결정
- 미출고 결제 주문 자동 환불(SLA) 도입 시: 이 ADR의 운영자 환불 명령을 그 worker가 재사용 가능한지 함께 검토
- `seller_account.seller_id` unique 제약 제거로 Seller 하나에 계정 여럿 허용 시: "연결된 계정 중 하나라도 `DISABLED`" 판정 재결정
- 운영자 자격증명 다수 분리 시: 감사의 `actor`가 사람을 지시하는지 재확인(현재 계정 정지 API와 같은 단일 Basic 사용자)
