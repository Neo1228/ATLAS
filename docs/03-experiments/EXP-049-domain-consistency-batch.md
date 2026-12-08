# EXP-049: 도메인 상태 전이·멱등성 결함 6건

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**추적 이슈:** [#440](https://github.com/Neo1228/ATLAS/issues/440)

**상태:** 코드 감사 + 회귀 테스트 (PostgreSQL 18.6 Testcontainers, 단위 테스트)

## 왜 이 작업을 했는가

읽기 전용 도메인 감사에서 정상 공개 API 호출 순서로 도달 가능한 결함 6건 확인. 각 결함의 코드 재확인 완료, 감사 주장 오류는 수정 없이 기록

## 결함과 수정

| # | 결함 | 수정 | 회귀 테스트 |
|---|---|---|---|
| 1 | 운영자가 지급을 FAILED 로 처리하면 같은 기간 재요청 불가 | V56: 기간 유니크를 `state <> 'FAILED'` 부분 인덱스로 교체 | `SettlementPayoutFailureRetryIntegrationTest` |
| 2 | 승격된 대기열 티켓의 가입 시점 만료 유지로 오래 기다린 구매자 슬롯 즉시 만료 | 승격 시 `expires_at = 획득 시각 + 그 티켓 캠페인의 TTL` | `AdmissionPromotionCheckoutWindowIntegrationTest` |
| 3 | `CANCEL_PENDING` 영구 정체 후 reconcile이 새 PayPal 주문 생성 | 결제 시도 행 펜스(`abandonUnstartedCheckout`) 성공 시에만 예약 해제, `CANCELLED` | `CheckoutCancelWithoutAttemptIntegrationTest` |
| 4 | FX provider 가 null 을 돌려주면 500 | null 을 캐시하지 않고 `PAYMENT_PROVIDER_UNAVAILABLE`(503) | `FxConversionServiceProviderUnavailableTest` |
| 5 | 결제 완료 캠페인 주문 취소가 200 no-op | `CONFLICT`(409), 환불 경로 안내 | `PaidOrderCancelContractIntegrationTest` |
| 6 | 환불 idempotency key 가 전 판매자에 걸쳐 전역 유니크 | V57: `(order_id, idempotency_key)` 유니크, provider 키 `order:<orderId>:<key>` | `OrderRefundLifecycleIntegrationTest#refundIdempotencyKeyIsScopedToOrderSoOtherSellersCanReuseIt` |

## 감사가 틀렸거나 부분적으로만 맞았던 것

- **#4**: 실제 ECOS provider 는 장애 시 이미 `PAYMENT_PROVIDER_UNAVAILABLE` 반환
  - 500 은 provider 가 예외 대신 null 을 돌려주는 경우에만 발생
  - 그 경로만 차단
- **#2**: 가입 시점 만료의 "총 예산" 의도 여부를 먼저 확인
  - 가입 즉시 슬롯을 받은 티켓은 `expires_at` 과 `checkout_slot_acquired_at` 을 같은 시각 기준으로 기록
  - 문서(D-041, ADR-0005, BR-001)도 TTL 을 캠페인별 체크아웃 window으로 취급
  - 승격 경로만 window을 갱신하지 않아 결함으로 판단

## #3 에서 처음 수정이 틀렸던 이유

첫 수정은 결제 시도 NOT_STARTED 시 즉시 예약 해제 후 `CANCELLED` 종결. 기존 단위 테스트 `CheckoutBehaviorTest#capturedPaymentWinsCancellationRaceAndIsRecorded` 가 이 결함 검출

`submit` 은 checkout 잠금 해제 후 provider 호출. 취소 시점의 NOT_STARTED 표시에도 곧 캡처 진행. 이때 예약 해제 시 **결제 성사·재고 해제 상태**

해결은 checkout 이 아니라 **결제 시도 행에 펜스**

```mermaid
sequenceDiagram
    participant C as cancel
    participant A as payment_attempt 행
    participant S as submit
    C->>A: 잠금, NOT_STARTED 면 VOIDED
    S->>A: submitCheckout 시작 가드 (NOT_STARTED 아님 → 반환)
    S->>A: reservePhase 잠금, terminal 이면 provider 호출 안 함
    Note over C,S: 펜스가 성공한 쪽에서만 예약을 푼다
```

펜스 실패(이미 provider 단계) 시 취소는 예약 유지, `CANCEL_PENDING` 상태에서 provider 결과로 수렴

## 근거 보강

- 주장: 공개 API 호출 순서로 도달 가능한 도메인 결함 6건 수정(V56 / V57 포함), 감사 주장 오류 1건은 기록만; - 측정 환경/표본: PostgreSQL 18.6 Testcontainers 통합 테스트 + 단위 테스트, 결함당 회귀 테스트 1개, 처리량 측정 미실시; - 가설: #2의 TTL은 캠페인별 체크아웃 window(D-041, ADR-0005, BR-001), #3의 안전 경계는 checkout이 아닌 payment_attempt 행; - 공식/재계산: 용량 공식 미해당; #6 키 스코프는 전역 유니크 → `(order_id, idempotency_key)`, provider 키 `order:<orderId>:<key>`; #3 펜스는 `NOT_STARTED` → `VOIDED` 조건; - 신뢰도/한계: 코드 감사 + 회귀 실측, #3 다중 스레드 경합은 mock 단위 테스트만, #6 V57 롤백은 전역 유니크 복구 불가, #1 FAILED 재생은 의도된 멱등; - 연결: 멱등 키 / 재시도 규칙은 [external-capacity-review](../02-decisions/external-capacity-review.md) §4.2, 결함 6건은 용량 주장 아님으로 [capacity-claim-register](../02-decisions/capacity-claim-register.md) §5 등록 대상 외; ## 한계

- #3 의 실제 다중 스레드 경합은 단위 테스트(mock)로만 재현
- 통합 테스트는 경합 직전 상태를 JDBC 로 만들어 펜스의 두 방향 확인
- #6 의 V57 롤백은 두 주문이 같은 키를 쓴 뒤에는 전역 유니크 복구 불가
- #1 의 같은 키 재요청 시 FAILED 지급 그대로 반환(의도된 멱등 재생), 새 지급은 새 키로만 생성
