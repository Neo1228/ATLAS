# ADR-0111: PayPal 기원 환불과 분쟁 기록

- 상태: Accepted — 사용자 지시 "핵심 문제를 제대로 고치고 최선안을 스스로 고른다"에 따른 에이전트 결정
  - 사용자 승인: `가정`, 지시 문구 해석이며 명시 승인 기록 0건
- 날짜: 2026-11-28
- 관련 결정 5건
  - [ADR-0011](ADR-0011-gross-capture-settlement-ledger.md): capture 총액 원장
  - [ADR-0032](ADR-0032-paypal-webhook-retry-queue.md): 웹훅 재시도
  - [ADR-0052](ADR-0052-settlement-fee-reserve-payout.md): 보류금 먼저 차감
  - [ADR-0100](ADR-0100-settlement-ledger-guards.md): V7 균형과 append-only
  - [ADR-0104](ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md): V10 잔액 마감
- 근거: 이슈 [#741](https://github.com/Neo1228/ATLAS/issues/741), `ProviderOriginatedMoneyEventIntegrationTest`(수정 전 main 4건 실패, 수정 뒤 4건 통과)

## 문제

- 웹훅 처리 범위: 우리가 시작한 capture와 환불만
- PayPal 대시보드 환불: `payment_refund_operation`에 같은 refund id 부재
  - 경로: 재시도 queue을 거쳐 운영자 dead letter로 종결
- `PAYMENT.CAPTURE.REVERSED`와 `PAYMENT.CAPTURE.DENIED`, `CUSTOMER.DISPUTE.*`: 처리 완료 표시만, 효과 0건
- 결과: 구매자 돈은 PayPal에서 반환, 판매자 지급 가능액(`SELLER_PAYABLE`)은 미감소
- 손실 구조: 보류율과 수수료율 기본값 0 bps, 지급 가능액은 capture 때 적립 → 차액이 플랫폼 손실
- 재현 환경: main(f00412d3), PostgreSQL 18.6, 실제 웹훅 경로 `PayPalWebhookService.handle`
  - 대시보드 전액 환불: 환불 분개 0건
  - 부분 환불 뒤 나머지 역전: 0건
  - 분쟁: 기록 0건

## PayPal 문서로 확인한 사건의 뜻

| 사건 | 공식 설명 | 자원 | 출처 |
|---|---|---|---|
| `PAYMENT.CAPTURE.REFUNDED` | "A merchant refunds a payment capture." | refund, capture는 `links[rel=up]`의 `/v2/payments/captures/{id}`로만 지시, `capture_id` 필드 부재 | [Webhook event names](https://developer.paypal.com/api/rest/webhooks/event-names/), [payments_payment_v2.json](https://raw.githubusercontent.com/paypal/paypal-rest-api-specifications/main/openapi/payments_payment_v2.json)의 `capture_refunded` 예시와 `refund` 스키마 |
| `PAYMENT.CAPTURE.REVERSED` | "PayPal reverses a payment capture." | 위 문서는 refund 자원으로 안내, 명세에 payload 예시 부재 | 같은 문서 |
| `PAYMENT.CAPTURE.DENIED` | "A payment capture is denied." | capture | 같은 문서 |
| `CUSTOMER.DISPUTE.CREATED/UPDATED/RESOLVED` | 분쟁 생성과 갱신, 해결 | dispute, `dispute_id`, `dispute_amount`, `disputed_transactions[].seller_transaction_id`, 결과 코드는 `RESOLVED_BUYER_FAVOUR`와 `RESOLVED_SELLER_FAVOUR`, `RESOLVED_WITH_PAYOUT`(PayPal 보호로 해결) | [customer_disputes_v1.json](https://raw.githubusercontent.com/paypal/paypal-rest-api-specifications/main/openapi/customer_disputes_v1.json) |

- 분쟁 결과 코드만으로 판매자 계정 차감 여부 판정 불가
- `RESOLVED_WITH_PAYOUT`: PayPal 보호로 종결된 경우
- 따라서 분쟁 사건으로 돈을 움직이지 않는 원칙
- `PAYMENT.CAPTURE.REVERSED` 관련 메서드: Refund captured payment
- 판매자 계정 자금 이동 시: PayPal이 capture 역전이나 환불을 별도 사건으로 전송, 원장은 그 사건으로 이동
- 문서 확인 결과: 분쟁 결과가 항상 역전 사건으로 이어진다는 문장 확인 0건
- 운영 처리: 분쟁 행을 검토 대기로 남기고 운영자가 대조

## 결정

1. 새 표 `payment_provider_adjustment`(V16)에 PayPal 기원 사건 기록
   - 환불과 역전: 같은 refund id 공간 → provider 자원 id 하나당 1행(부분 유일 인덱스)
   - 성격: 원장이 아니라 원장 반영 사실과 검토 queue 보관
2. 우리 operation과 짝 없는 환불의 판별 순서
   - 전제: 우리 환불은 operation commit 뒤 PayPal 호출
   - 1단계: 웹훅 도착 시 같은 결제 시도에 refund id 없는 우리 operation(FAILED 제외) 존재 시 우리 환불 가능성으로 보고 재시도
   - 2단계: refund id 재조회, 그 사이 id 저장 시 재시도가 기존 짝짓기 경로 사용
   - 3단계: 둘 다 아니면 외부 환불로 판정
   - 역전: PayPal 시작이므로 이 검사 미적용
   - ADR-0116 2.3절 변경: 두 조회를 같은 capture의 id 미저장 작업과 그 refund id 작업을 함께 `FOR UPDATE`로 잠그는 한 문장으로 통합
     - 결제 시도 잠금 아래 재조회: 0건
     - 판정 순서: 동일
3. 금액 환산
   - 기준: 결제 시도의 capture 비율로 원화 변환
   - 전액 조건: capture 남은 금액(우리 환불과 기존 외부 환불 차감) 전부면 남은 원화 전부 사용
   - 일부: 내림
   - 효과: 판매자 차감이 실제보다 커지지 않음, 분할 시 마지막 건이 나머지 정합
   - `REVIEW` 조건 3건: 남은 금액 초과, 통화 불일치, 결제 시도가 `CAPTURED` 아님
     - 조치: 돈을 움직이지 않고 `REVIEW` 기록
4. 원장 반영
   - 주체: 주문 계층 `OrderRefundService.applyProviderAdjustment`, 웹훅과 같은 트랜잭션
   - 단계: 우리 환불과 같은 두 단계
   - `settlement.reserveRefund`: 미지급 송금 취소
   - `settlement.recordRefund`: `PSP_CLEARING` 대변과 `SELLER_RESERVE`→`SELLER_PAYABLE` 차변
   - `source_refund_id`: adjustment id
   - 자동 적용: V7 균형 트리거와 append-only 트리거, V10 마감 꼬리 합산, 정산서 환불 합계에 무변경 적용
   - 멱등 3겹: 웹훅 event id, provider 자원 id 유일 인덱스, `settlement_journal.source_refund_id` 유일과 사실 비교
5. 다중 판매자 checkout
   - 판정 근거: provider 금액 차감 대상 판매자를 정할 근거 0건
   - 조치: `MULTI_SELLER_CAPTURE` 사유로 `REVIEW` 기록
6. 분쟁과 capture 거절
   - 처리: `REVIEW` 기록, 돈 미이동
   - 후속 사건: 마지막 provider 상태만 갱신
   - [ADR-0115](ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md) 1절 대체: 진행 중 분쟁 금액만큼 송금 보류, `RESOLVED_BUYER_FAVOUR`일 때만 반환 금액 차감
7. 미매칭 사건
   - 대상: capture를 우리 결제 시도로 찾지 못하는 환불과 역전
   - 처리: 이전처럼 재시도 뒤 운영자 dead letter(ADR-0032)

## 대안과 기각 이유

| 안 | 근거 | 결정 |
|---|---|---|
| 외부 환불을 `payment_refund_operation`에 넣고 `reconcilePayPalRefund`로 반영 | 그 경로는 `order_refund_request`(품목, 수량) 전제, 외부 환불에는 품목 부재 | ✗ 기각 |
| 응답이 끊긴 우리 환불과 외부 환불을 `custom_id`로 구분 | 공식 `refund` 스키마에 `custom_id` 존재, 배포 전 환불에는 값 부재 | ✗ 기각 |
| 분쟁 생성 때 판매자 지급 보류 또는 보류금 이동 | 결과 코드만으로 판매자 차감 여부 결정 전(`RESOLVED_WITH_PAYOUT`), 돈을 움직이는 결정은 역전 사건이 확정 | ✗ 기각 |
| 다중 판매자 capture 부분 환불을 배분액 비율로 분할 | 환불된 판매자 상품이 사건에 없음, 비율 배분은 다른 판매자에게 손실 전가 | ✗ 기각(검토로 보냄) |
| 위 1~7 | `ProviderOriginatedMoneyEventIntegrationTest` 4건과 아래 변이 시험 | ✓ 채택 |

- 외부 환불의 기존 경로 기각 보강: 재고 복원과 반품 상태의 허위 생성 필요
- `custom_id` 기각 보강: 대시보드 환불의 값 부재 보장 확인 0건, 2번 순서 논리는 payload 비의존

## 변이 시험

- 방식: 새 가드를 하나씩 없애고 같은 시험 클래스 실행

| 없앤 것 | 결과 |
|---|---|
| id 없는 우리 operation이 있으면 재시도로 돌리는 검사 | ✓ 잡힘, 응답을 잃은 우리 환불이 외부 환불로 1건 기록 |
| capture 남은 금액 전부면 남은 원화 전부를 쓰는 규칙 | ✓ 잡힘, 부분 환불과 역전의 합이 capture 원화보다 1원 부족(9,998원) |
| refund 자원의 `links[rel=up]`에서 capture id를 읽는 파싱 | ✓ 잡힘, 환불 분개 0건(main과 같음) |
| 분쟁을 검토 경로로 보내는 분기 | ✓ 잡힘, 분쟁이 금전 경로로 이동 |
| provider id 조회 하나만, 또는 유일 인덱스 하나만 | 살아남음, 같은 종류 중복은 `(kind, provider_resource_id)` 유일 인덱스가 차단, 전액 중복은 남은 금액 검사가 차단 |
| provider id 조회와 두 유일 인덱스를 모두 | ✓ 잡힘, 같은 부분 환불이 두 번 차감(합 6,692원, 기대 9,999원) |

## 결과

- 대시보드 전액 환불: 판매자 몫(`SELLER_PAYABLE`+`SELLER_RESERVE`)에서 capture 원화만큼 1회 차감
  - 같은 refund id 2회 수신에도 1회
- 부분 환불 뒤 나머지 역전의 합: capture 원화와 동일
- 분쟁 생성: 원장 무변경, `REVIEW` 행 1건
- 응답을 잃은 우리 환불의 웹훅: 외부 환불로 미기록
  - 우리 환불 확정 뒤 환불 분개: 1건
- 주문 화면: 환불 상태와 환불 요약이 외부 환불을 모름
  - 운영 화면과 지표: 이 PR에 미포함
  - `REVIEW` 행 조회: `payment_provider_adjustment_review` 인덱스

## 롤백

- V16: 새 표 하나만 생성
- 이전 jar: 새 표 미사용, 외부 사건은 예전처럼 dead letter나 무효과 처리로 복귀
- 기존 환불 분개: V7 append-only라 미삭제
  - 되돌릴 때: 반대 분개를 운영자가 기록

## 재검토 조건

- `REVIEW` 행 중 `MULTI_SELLER_CAPTURE`가 한 달 1건 초과 시: 품목 단위 배분 규칙 결정
- `PAYMENT.CAPTURE.REVERSED` payload가 refund 자원이 아닌 모양(예: `links[rel=up]` 부재)으로 도착하는 경우
  - 결과: 해당 사건이 dead letter로 이동
  - 대응: 실제 payload로 파싱 수정
- 분쟁 판매자 패소 종결인데 역전과 환불 사건 부재 사례 1건 이상 확인 시: 분쟁 결과로 원장을 움직이는 규칙 재결정
- 응답을 잃은 우리 환불이 `PENDING`/`UNKNOWN`으로 웹훅 재시도 window(ADR-0032)보다 오래 남은 사례 발생 시
  - 외부 환불이 dead letter로 간 경우: 환불 요청에 `custom_id`를 실어 구분하는 안 재측정

## 검증 상태

- `측정`: `ProviderOriginatedMoneyEventIntegrationTest` 4건, 수정 전 4건 실패 / 수정 뒤 4건 통과
- `측정`: 변이 6종 중 5종 검출, 중복 차단은 유일 인덱스와 남은 금액 검사로 확인
- `가정`: 멀티 Seller capture의 판매자 판정 근거 0건, `REVIEW` 보류
- `설계상 제외`: 분쟁 결과와 은행 / PayPal 실제 돈 이동의 대조, 외부 원장 접근 범위 밖
- `운영 게이트`: Live 대시보드 환불 / 분쟁 실사건, PayPal 자격과 실제 자금 확인 전 일반화 차단
