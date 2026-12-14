# ADR-0029: 주문 결제·재고 복구 계약

- 상태: ✓ 확정, 일부 대체됨(durable dispatch와 local application은 ADR-0046)
- 날짜: 2026-11-10

## 배경

- 상태 소유자 분리
  - 주문, payment provider, inventory
  - refund, settlement
- 외부 provider timeout: 결제 실행 전 단계는 미해당
- 여러 모듈 상태의 단일 `success/failure` 축약: 중복 capture·재고 조기 해제 위험
- 이 문서: 기존 구현과 선행 ADR 계약의 단일 연결
- 현재 구현 초과 분산 workflow 인프라: 신규 결정 미포함

> 결정 범위 업데이트: provider retry와 client replay 선택, 실제 commit 사이 crash window 확인
> 주문, checkout, refund intent의 durable dispatch와 local application은 [ADR-0046](ADR-0046-order-payment-transactional-outbox.md) 대체
> 아래 기존 provider idempotency, SSOT, inventory-release 계약 유효

## 현재 계약

| 대상 | 상태/권한 계약 | 근거 |
|---|---|---|
| 결제 요청 중복 | owner별 attempt 1건, operation별 고정 request ID, 신규 작업 새 key | `PaymentAttemptRepository`, `PaymentServiceImpl`; ADR-0026 |
| 결제 결과 불명 | 완료·거절 미해당, 동일 attempt와 request ID 재대조, 두 번째 attempt 금지 | `PaymentState`, `PaymentServiceImpl`, `OrderServiceImpl`; BR-003/INV-004 |
| 재고 hold | checkout 예약, capture 확정 시 claim, 불명확 시 유지, non-payment 후 반환 | `InventoryServiceImpl`, `CheckoutPaymentServiceImpl`, BR-002/BR-003/INV-004 |
| 금액과 통화 | snapshot·checkout total 기준, 원장 KRW, USD FX 스냅샷 | `PurchaseOrder`, `OrderItem`, ADR-0011/ADR-0013/ADR-0024/ADR-0030 |
| 환불 소유권 | Order: eligibility/quantity/inspection, Payment: refund | `OrderRefundServiceImpl`, `PaymentRefundOperation`, ADR-0013/ADR-0026 |
| Settlement | capture/refund 회계 기록, operational status 대체 미해당 | `SettlementServiceImpl`, ADR-0011, D-066/D-068 |
| Checkout expiry | Unsubmitted `RESERVED`만 sweep, submitted/pending/unknown은 TTL 해제 금지 | `OrderServiceImpl`, `CheckoutPaymentServiceImpl`, ADR-0010/ADR-0016 |
| Webhook | 서명: sender authenticity만, event: ID·facts 대조, duplicate 1회 | `PayPalWebhookService`, `PaymentServiceImpl`; ADR-0026 |

## 결정

- 각 모듈: 위 표의 자기 상태 소유
- 한 모듈 성공 응답만으로 다른 모듈 상태 완료 해석 금지
- Request/correlation ID: 진단용, idempotency key 미해당
- Idempotency key: 업무 작업 재전송 식별자, provider request ID와 범위 분리
- Caller/operator: pending/unknown을 terminal failure/success로 미표시
- Reconciliation 결과 반영 후에만 definitive state 반환
- Order/payment owner lock: 같은 owner 상충 작업의 프로세스 내 직렬화
  - 기존 256 hash stripe: 다른 owner까지 같은 monitor 묶음, provider 응답 대기
  - 현행: holder/waiter 참조 수 추적 UUID별 registry, 마지막 사용 뒤 회수
  - 같은 owner 직렬화 유지
- Registry: JVM 내부 owner lock, 같은 프로세스 중복 owner 작업만 직렬화
- 여러 instance 간 조정: 미수행
- Cross-instance capture/void arbitration: PaymentAttempt row lock과 DB 상태 전이
- Provider request ID: 같은 operation 재전송 식별자, phase 간 우선순위 미결정
- 새 `saga`, `outbox`, queue, 분산 lock 미도입
  - 현행: DB transaction, row lock, unique constraint
  - durable operation row, provider retry ID
  - 추가 운영 인프라: 장애·지연 근거 발생 시 별도 결정

### 반품 검수와 PayPal 환불

```mermaid
sequenceDiagram
    participant API as Order API
    participant DB as PostgreSQL
    participant PSP as PayPal
    API->>DB: TX1 — Order/Return 잠금·검수 결과·금액 snapshot·환불 ID 저장
    DB-->>API: Commit
    API->>PSP: 안정적인 return-{returnId}로 refund 요청
    PSP-->>API: Provider 결과
    API->>DB: TX2 — 검수 상태 확정
    DB-->>API: Commit
```

- TX1: order/return row 잠금, 검수 결과와 durable refund request 동시 저장
- Provider 응답 전 반품 상태: `RECEIVED`
- PayPal 호출: TX1 commit 후 실행
- Provider 지연 중 DB lock·connection 미점유
- 후속 DB 실패에도 refund ID 보존
- 준비 메서드: `MANDATORY`
- 검수 transaction 밖 호출 거부, 검수 사실·refund request 분리 commit 방지
- `V15__order_return_reason.sql`의 `order_return_item_refund` CHECK: `refund_id`/`refund_amount_won` 동시 공백 또는 양수 금액·ID 동시 저장
- 첫 flush: 검수 결과만 저장
- 준비된 refund ID 수신 후 금액·ID를 같은 transaction 기록
- `RECEIVED` 동일 검수 재시도: 저장된 검수 결과·refund request 재사용
- `PENDING`/`UNKNOWN`: 완료 처리와 새 ID 재호출 금지, 기존 결제 대사, webhook 경로 사용
- Provider 호출 전 준비 refund: 같은 검수 요청 재전송 복구
- 근거 없는 자동 worker/outbox: 미추가
- `REFUND_RECORDED`/`PARTIALLY_RECORDED`: 로컬 refund request·검수 결과 기록, provider 자금 이동 완료 미해당
- 별도 `paymentStatus`: durable refund record 최신 상태 반환
  - 환불 전 `NOT_APPLICABLE`
  - 이후 `PENDING`/`UNKNOWN`/`COMPLETED`/`FAILED`
- Return 상태·payment 실행 결과 혼동 금지

## 근거와 대안

### 절충과 후속 도입 기준

- 동기 DB 처리·provider retry: 운영 인프라 단순, 현재 단일 서비스 배포 모델 적합
- 대가: request latency의 provider/API/DB 처리 시간 의존
- Webhook 처리 실패: provider retry 의존
- 별도 dispatcher·queue 운영 부담 대비 현재 증거상 낮은 비용 선택
- Outbox/worker 또는 durable saga 재평가 증거
  - webhook/provider retry만으로 unresolved operation age/SLO 미충족
  - reconciliation 작업 지속 누락
  - burst/latency 측정의 동기 처리 한계 확인
  - 여러 독립 배포/DB 경계로 현재 transaction 원자성 미보장
- 재평가 시 지표, 장애모드, 복구 운영, migration plan 동시 제출

## 검증

- CI PostgreSQL integration tests
  - DB transaction/idempotency
  - service instance 간 capture-vs-void phase arbitration
- PayPal contract tests: HTTP stub 사용
  - provider sandbox delivery: `운영 게이트`(PayPal sandbox 자격 필요, 수용 기준 = delivery webhook 수신, 차단 대상 = provider behavior 단정)
  - same request ID 동시 요청: `운영 게이트`(provider 동시 처리 확인 필요, 수용 기준 = 중복 거부 또는 단일 결과, 차단 대상 = ambiguity 판정)
  - endpoint-specific retention period: `운영 게이트`(PayPal API 문서·계정 정책 확인, 수용 기준 = endpoint별 보존 기간 확보)
- 이 ADR: tests 검증 DB contract와 `운영 게이트` provider behavior 분리
- `운영 게이트` provider behavior: established 주장 금지

## 다중 인스턴스 결제 단계 중재

```mermaid
sequenceDiagram
    participant API as Payment API
    participant DB as PaymentAttempt row
    participant PSP as PayPal
    API->>DB: 짧은 TX에서 PESSIMISTIC_WRITE lock
    alt capture phase wins
        DB-->>API: CAPTURE_PENDING commit
        API->>PSP: capture with stable request ID
    else void phase wins
        DB-->>API: VOID_PENDING commit
        API->>PSP: void with stable request ID
    end
    PSP-->>API: provider result
    API->>DB: 새 TX에서 row 재잠금·phase/request ID 확인
    DB-->>API: 현재 phase와 일치할 때만 결과 반영
```

- Capture/void: `AUTHORIZED` row short transaction + `PESSIMISTIC_WRITE` lock, 최초 선택 phase 기록
- 반대 phase 요청: 기존 pending 상태 준수, 상충 PSP 요청 미전송
- PSP 호출: commit 후 실행, 외부 HTTP 동안 DB lock/connection 미점유
- 결과 반영: 새 transaction row reload, phase·stable request ID 확인
- 더 앞선 terminal/advanced state: 늦은 응답으로 미덮어쓰기
- Authorization: create-order와 approval-authorize request ID 분리
- Durable retry identity: 기존 pending state, phase, deterministic request ID 조합
- 재시작 후 같은 phase: 같은 ID 사용
- 같은 ID 동시 요청: provider 거부 가능, 결과 ambiguity 판정
- Finalizer: 확인된 선행 성공 상태 보존
- PayPal [idempotency 안내](https://developer.paypal.com/reference/guidelines/idempotency): 중복 제거는 provider ID 보유 기간 한정, endpoint별 보존 기간은 API 문서 확인
- Create/authorize/capture/void 정확한 보존 기간: `운영 게이트`(PayPal API 문서·계정 정책 확인, 차단 대상 = 오래된 재전송 단정)
- `PayPalRestClient`: order/refund 조회 제공, authorization/capture 상태 조회 미제공
- Create-order 응답 유실 전 `providerOrderId` 미저장 시 resource ID 조회 불가
- 오래된 capture/void `UNKNOWN`: authorization 상태 확인 대상
- 무기한 자동 retry 안전성: 미주장
- JVM 내부 owner lock: 최적화 전용
- 구버전: DB phase arbitration 미지원
- 첫 전환: 기존 결제 인스턴스·진행 중 owner 작업 drain
- 모든 활성 인스턴스 새 상태 전이 지원 후 다중 인스턴스 traffic 허용
- 구현: [PaymentServiceImpl](../../../atlas-payment/src/main/java/com/atlas/payment/service/impl/PaymentServiceImpl.java), [PaymentAttemptRepository](../../../atlas-payment/src/main/java/com/atlas/payment/repository/PaymentAttemptRepository.java)
- 동시 capture/void 검증: [PaymentLifecycleIntegrationTest](../../../atlas-application/src/test/java/com/atlas/payment/PaymentLifecycleIntegrationTest.java)

## 구매자 결제 상태 조회

- `GET /api/orders/{orderId}/payment/status`: 소유 주문 결제 상태·안전한 다음 동작 반환
- GET 금지: 결제 시도 생성, provider 호출
- GET 금지: reconcile, capture, void
- 미노출: PayPal ID, payload, credential
- `UNKNOWN`, `AUTHORIZATION_PENDING`, `CAPTURE_PENDING`, `VOID_PENDING`: `WAIT`
- `CAPTURED`, `VOIDED`: `NO_ACTION`
- `RETRY_PAYMENT` 조건
  - 주문 `RESERVED`
  - 결제 `NOT_STARTED` 또는 부재
  - checkout 만료 시각 전
- 그 밖의 상태: 자동 재시도 비권장, `CONTACT_SUPPORT`
- 주문 ownership: 기존 `/api/orders/{orderId}` 경계 검사
- 상태 판정: 보수 유지, ambiguous provider 결과의 실패·재시도 가능 단정 금지
- [Issue #273](https://github.com/Neo1228/ATLAS/issues/273)

## 검증 상태

- DB transaction / idempotency: `측정`(CI PostgreSQL integration tests)
- cross-instance capture/void: `측정`(`PaymentLifecycleIntegrationTest`, 단일 DB)
- sandbox delivery / 동시 동일 request ID: `운영 게이트`(PayPal sandbox 자격)
- endpoint별 보존 기간: `운영 게이트`(PayPal API 문서)
- provider behavior 단정: `설계상 제외`(HTTP stub contract tests 범위 밖)

## 정정

- 정정: 구 `V15__order_returns.sql`은 현재 `V15__order_return_reason.sql`
