# 결제 승인 복귀 시 중복 승인 요청 억제와 만료 후 복구 검증

- Refs #1342, [제안 원문](https://github.com/Neo1228/ATLAS/issues/1342), 2026-12-16
- 로컬 구현과 후보 B 검증, A/B 전후 비교와 실제 결제 미실행, [검증 기록 EXP-227](../03-experiments/EXP-227-approval-reentry.md)

## 문서 기준

### 기준선

기준선은 `main`의 `5d9d63ac27686c341274003c651ff2b2214ff9a0`이며, 경로는 이 작업트리의 루트 기준이다. 신규 표본과 지연, 예산, 예시 금액, 목표는 **추정**이다.

과거 측정과 현재 코드 상수만 사실로 표시한다.

### 시작점

`CrossInstancePaymentRaceTest`에서 같은 결제에 대해 별도 소유자 락을 가진 두 서비스가 복귀했을 때 **주문 조회, 승인 변경 호출, 중복 제거된 승인 효과**를 각각 센다. 회귀 시험을 통과시키기 위해 대역의 중복 제거를 끄거나 두 번째 요청을 누락시키지 않는다.

## 목적

**문제:** 구매자가 같은 결제 화면에서 두 번 돌아오면 승인을 중복 요청하거나 늦게 온 응답으로 이미 끝난 결제를 잘못 처리할 가능성이 있다.

첫 응답이 빨라도 결제가 끝났다는 뜻은 아니다. 대기 중인 구매자에게 잘못된 실패를 보이거나, 승인 결과가 불명인데 재고를 풀거나, 확정 후 다시 승인하는 경로를 함께 막아야 한다. 중복 호출 수는 금전 피해의 증명이 아니다.

### 성공 조건

정상 중첩에서 승인 변경 호출은 승인 대상 ID마다 정확히 1회로 제한한다. 매입까지 성공한 표본은 매입 효과 1회와 원장(ledger) 매입 분개 1개로 대조하고, 결제, 주문, 재고, 쿠폰의 최종 결과가 일치해야 한다.

오류, 중복 효과, 낡은 응답의 상태 덮어쓰기, 조기 재고 해제는 각각 0건을 기준으로 한다.

### 장애 판정

장애 구간에서는 네트워크 호출 횟수 1회를 약속하지 않는다. 확인 가능한 결과의 복구 시간과 끝까지 불명인 결과의 검토 사유, 책임자, 다음 동작을 별도로 평가한다. 지연과 최종 미확정 수가 나빠졌다면 승인 호출 수만으로 채택하지 않는다.

### 범위 밖(Non-goals)

실제 PayPal, Sandbox, 실계정, 자금 이동, 웹훅 서명 정책, 매입 정책, 신규 환율 결정 변경, 실배포, 처리량 벤치마크, 외부의 정확히 한 번 처리 보장. 단일 호스트의 두 프로세스 통합 시험은 실제 결제 사업자나 운영 환경의 성능 증거가 아니다.

## 근거와 설계

### 사실(Fact)

다음은 구현 전 기준선에서 확인한 제약과 그 검증 가치다.

#### 불명 결과의 확인 순서

**근거:** [FR-017·BR-017·INV-014](../01-requirements/requirements-index.md) 224–230, 996–1004, 1074–1080행, [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md)

결과가 불명확하면 먼저 조회한다. 저장한 금액·통화와 대조하기 전에 완료 처리하지 않는다.

승인과 매입의 키·효과를 분리한다. 환율을 다시 계산해 주문을 고치지 않는다.

#### 두 서비스와 두 프로세스의 차이

**근거:** [D-210](../00-governance/decision-log.md), [ADR-0120](../02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md) 결정 6, [EXP-129](../03-experiments/EXP-129-payment-provider-phase-claim-multi-instance.md)

일반 단계는 행 잠금과 DB 시계로 실행자를 정하지만, 당시 문서에서는 승인 복귀를 조회 경로로 설명했다. EXP-129가 비교한 대상은 한 JVM에서 실행한 두 서비스다.

조회 뒤 변경 요청이 나온다는 사실을 추적해야 한다. 두 서비스와 서로 다른 두 OS 프로세스를 구분한다.

#### 복귀의 실행권과 최종 쓰기

**근거:** [PaymentServiceImpl.java](../../Atlas-payment/src/main/java/com/atlas/payment/service/impl/PaymentServiceImpl.java) 185–219, 593–645, 669–706행

`completeApprovalForOwner`는 owner, 반환값, 상태를 확인한 뒤 claimToken 없이 `PhaseStart`를 만들고 `activateAttemptFromBuyer`를 호출한다. `reservePhase`는 일반 경로만 점유한다. `finalizePhase`는 토큰 불일치와 최종 상태, 단계, 요청 ID를 검사한다.

마지막 쓰기 차단만으로 앞선 승인 호출 비용은 없어지지 않는다. 토큰이 같고 시간만 지났을 때와 이미 다른 실행자가 가져갔을 때를 구분한다.

#### 구매자 대기와 승인 결과의 구별

**근거:** [PayPalPaymentProvider.java](../../Atlas-payment/src/main/java/com/atlas/payment/provider/paypal/PayPalPaymentProvider.java) 65–78, 179–221, 235–259행, [PayPalRestClient.java](../../Atlas-payment/src/main/java/com/atlas/payment/provider/paypal/PayPalRestClient.java) 97–133행

경로는 `completeApproval → getOrder → validateOrderAmount → orderStatusResult`이며, APPROVED일 때 `authorizeApproved → authorizeOrder`로 POST한다.

CREATED 등 구매자 대기와 실제 authorization PENDING은 둘 다 응답의 PENDING으로 나타날 여지가 있다.

대기 상태 하나만으로 자금이 없다고 판단하면 안 된다. 승인 ID, 조회 출처, 송신 여부를 구분한다.

#### 복귀 작업의 활성화 범위

**근거:** [PaymentRecoveryRepository.java](../../Atlas-payment/src/main/java/com/atlas/payment/repository/PaymentRecoveryRepository.java) 47–90, 467행 이하, [PaymentRecoveryScheduler.java](../../Atlas-application/src/main/java/com/atlas/application/service/PaymentRecoveryScheduler.java) 237–280, 302–310, 380–397행

`activateAttemptFromBuyer`는 PENDING·WAITING_FOR_BUYER의 시도 횟수와 시간 창, 작업 점유를 초기화한다. 만료 시 `resolveExpiredApproval` 다음에 owner 대조도 호출된다.

패자의 재활성화는 차단한다. 작업 점유와 외부 호출 점유를 혼동하면 정상 복구의 실행권까지 잃는다.

#### 만료 처리와 안정된 요청 ID

**근거:** [PaymentServiceImpl.java](../../Atlas-payment/src/main/java/com/atlas/payment/service/impl/PaymentServiceImpl.java) 288–343, 720–747, 838–891행. 만료 처리에서 재대조한 뒤 별도 트랜잭션에서 최신 행과 유효 점유, 상태를 확인해도 VOIDED로 닫힐 가능성이 있다.

`stableRequestId`는 UTF-8의 `attemptId + ":" + operation`에서 이름 기반 UUID를 만든다.

점유 경쟁에서 돌려받은 로컬 pending과 지금 직접 확인한 구매자 미승인은 근거 강도가 다르다.

#### 원격 재고와 매입 순서

**근거:** [CheckoutPaymentServiceImpl.java](../../Atlas-order/src/main/java/com/atlas/order/service/impl/CheckoutPaymentServiceImpl.java) 222–283행, [OrderServiceImpl.java](../../Atlas-order/src/main/java/com/atlas/order/service/impl/OrderServiceImpl.java) 254–272행

복귀 뒤 대기·불명이면 상태를 반영하고 나머지는 대조한다. 원격 재고 checkout은 `claimBeforeCapture`가 필요하다.

복귀 경로에서 매입까지 자동 진행하는 일반 메서드로 단순 치환하지 않는다.

**과거 기준과 현재 기준을 분리한다.** [EXP-132](../03-experiments/EXP-132-two-jvm-payment-capture-remeasurement.md)에서 100건씩 평가했을 때, 이전 방식과 #798 적용 후 대표 회차에 승인 호출은 각각 198회와 199회, 매입 호출은 196회와 100회였다. 적용 후 99개 승인 ID가 2회 이상 호출됐다. 측정 당시 승인 지연 50ms, 매입 80ms인 로컬 대역이었다. 이는 현 SHA의 기준선도, 실제 중복 결제 건수도 아니다.

### 네 시계와 두 종류의 점유

#### 1. 구매자 복귀 기한

[application.yml](../../Atlas-application/src/main/resources/application.yml) 325–353행의 기본값은 `approval-ttl=PT30M`이다. `approval_expires_at` 경과는 바로 승인 취소할 근거가 아니라 재확인할 조건이다.

#### 2. 외부 호출 점유

[PaymentAttemptRepository.java](../../Atlas-payment/src/main/java/com/atlas/payment/repository/PaymentAttemptRepository.java)의 `databaseNow()`는 `clock_timestamp()`를 읽는다. [V22](../../Atlas-application/src/main/resources/db/migration/V22__payment_attempt_provider_phase_claim.sql)는 `provider_call_claim_token`과 `provider_call_claim_until`의 null 쌍을 강제한다.

`phaseCallClaimTtl`의 기본 계산인 `3 × (2초 + 10초) + 5초 = 41초`는 외부 응답 완료의 절대 상한이 아니다.

#### 3. 복구 작업 점유

외부 호출 점유와 별개로 `payment_recovery_job.lease_token/lease_until`을 관리한다. 기한과 예산은 [ADR-0106](../02-decisions/adr/ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md)을 따른다.

기본 최초 지연 30초, 조회 주기 1초, batch 10, 작업 점유 60초, 결과 기록 202회, 버려진 점유 8회, 최대 24시간, backoff 1초~15분이다.

#### 4. 실제 승인 유효기한

[PaymentAttempt.java](../../Atlas-payment/src/main/java/com/atlas/payment/persistence/entity/PaymentAttempt.java)의 `authorization_expires_at`과 조회 결과가 근거다. [ADR-0090](../02-decisions/adr/ADR-0090-paypal-rejection-rules-sandbox-evidence-and-expiry-guard.md)과 [ADR-0108](../02-decisions/adr/ADR-0108-paypal-request-id-reuse-limit.md)의 거절, 요청 ID 조건을 보존한다. 요청 ID 기억 기간과 승인 기한은 다른 값이다. ADR-0108의 환불 재전송 상한을 승인에 복사하지 않는다. 키 보존 근거가 불충분하면 같은 키라는 이유만으로 승인 요청을 다시 보내지 않는다. 최신 주문 조회에서 `APPROVED`와 해당 시도, 금액의 일치를 확인해 허용되는 경로만 진행하고, 이미 승인됐다면 기존 결과를 적용한다. 조회가 불명확하면 재조회, 검토로 남긴다. #1330의 [ADR-0194](../02-decisions/adr/ADR-0194-http-request-total-deadline.md)는 위치 호출, 예약 웹훅의 근거이지 이 승인 전체가 41초 안에 끝난다는 증거가 아니다.

### 가정(Assumption)과 대안

네 가정을 따로 검증하고, 가정별로 다음 선택을 정한다.

#### A1. 중복 승인 요청

두 복귀가 같은 APPROVED를 보면 중복 POST한다. 이전 수치와 무점유 경로가 근거다.

**검증:** T1에서 실제 겹침·ID별 조회와 승인 횟수를 현재 코드로 재측정한다.

**반례에 따른 선택:** 정상 중첩이 확인된 모든 반복에서 중복이 없다면 비용 절감 목적의 점유 확대는 기각한다.

#### A2. 실행권 점유와 응답 지연

기존 점유를 복귀까지 넓히면 큰 대기 비용 없이 실행자가 하나로 줄어들 것으로 예상한다.

**검증:** T2·T9의 대기 p95/p99, 재조회, 입력 누락, 완료 시간을 함께 비교한다.

**반례에 따른 선택:** 단순 고정 ID 방식 유지 또는 1회 제한 재조회만 별도 대조한다.

#### A3. 대기 상태에 섞인 미확정 결과

반환된 PENDING에는 실제 미승인 외에 다른 실행자 진행·미확정이 섞인다.

**검증:** T3–T7에서 근거 없는 VOIDED, 승인 ID 유실, 재고 반환을 검사한다.

**반례에 따른 선택:** 낡은 관측이 불가능함을 확인하더라도 같은 상태명만으로 판단하지 않도록 최소 회귀 시험은 남긴다.

#### A4. 복구 작업 예산의 초기화

패자가 복구 작업을 반복해서 초기화하면 지연이 끝나지 않을 가능성이 있다.

**검증:** T2·T8에서 같은 job의 `attempt_count`, `retry_window_started_at`, `lease_token`, `available_at` 전후를 비교한다.

**반례에 따른 선택:** 실제 job의 중복 교란이 없으면 복구 SQL 공통부를 바꾸지 않는다.

#### 현행 고정 ID만 유지

추가 상태가 없고 복구 계약이 단순하므로 A1이 재현되지 않으면 이 방식을 택한다. A3의 안전성 결함은 비용 측정과 관계없이 따로 고친다.

#### 조회한 뒤 POST 직전에만 점유

단순 조회 병렬성을 유지하지만 조회 후 다른 실행자가 승인했는지 다시 확인해야 한다. 서비스와 제공자 사이에 중간 결과 계약과 새 경쟁 구간이 생긴다. 엔드포인트별 조회 감소가 목표가 아닌 이 단계에서는 보류한다.

#### 우선 후보 B: 조회부터 승인까지 기존 점유 사용

기존 행을 잠깐 점유하되 외부 호출 중에는 연결을 반환하고, 패자는 즉시 현재 상태를 받는다. 조회만 할 요청도 잠시 대기해야 한다.

JVM 내부 락을 확대해도 다른 서버의 경합은 막지 못한다. 외부 호출 동안 행 잠금을 유지하는 방식은 자원 비용 때문에 제외한다.

## 시각화와 구현 순서

```mermaid
sequenceDiagram
    participant A as 복귀 A
    participant D as 결제 시도
    participant P as 시험 전용 제공자
    participant B as 복귀 B 또는 복구
    A->>D: 주문·반환값 검증, 토큰 a와 기한 저장 후 커밋
    A->>P: 주문 조회, APPROVED일 때만 승인
    B->>D: 같은 시도 재확인
    alt a가 유효함
        D-->>B: 진행 상태, 변경 호출과 만료 종결 금지
    else a가 만료되고 결과 미확정
        B->>D: 토큰 b 저장, 과거 호출 불명 보존
        B->>P: 저장된 주문부터 대조
        P-->>B: 승인·매입 증거 또는 불명
        B->>D: b와 현재 단계가 일치할 때만 반영
    end
    P-->>A: 늦은 응답
    A->>D: a 불일치 시 이전 상태·점유 복원 금지
```

`P` = `Atlas-payment/src/main/java/com/atlas/payment`, `O` = `Atlas-order/src/main/java/com/atlas/order/service/impl`, `A` = `Atlas-application/src/main/java/com/atlas/application`, `T` = `Atlas-application/src/test/java/com/atlas`. 아래 1–9는 사전 계획이며, 실제 파일과 편차는 구현 대조에 기록했다.

### 구현 단계

#### 1. 재현 먼저

`T/payment/CrossInstancePaymentRaceTest.java`의 `newPaymentService`와 `separateInstanceLocksAllowOnlyOneCaptureCall` 패턴을 이용해 복귀 경쟁을 추가한다. 신규 프로토콜 분기 단위 시험은 `Atlas-payment/src/test/java/com/atlas/payment/provider/paypal/PayPalPaymentProviderTest.java`에 추가한다. `T/payment/PaymentLifecycleIntegrationTest.java`의 `lostAuthorizationResponseIsUnknownAndRecoversWithTheSameProviderRequestId` 및 `expiredApprovalSweepDoesNotVoidWhileAnotherInstanceOwnsTheClaim`을 보존한다. 기존 인위적 유효 토큰 삽입 외에 실제 A 복귀로 점유를 만들고 B가 만료 처리를 시도하게 한다.

#### 2. 시작 트랜잭션

`P/service/impl/PaymentServiceImpl.java`의 `completeApprovalForOwner`와 `reservePhase`가 공통으로 쓸 **이미 잠근 현재 행**의 점유 함수만 추출한다. 순서는 owner 조회, 반환값 일치 검사 → 현재 단계, 상태 검사 → DB 시각 판정이다. `until > now`면 패자는 `request=null`인 현재 상태를 반환하고 복구 작업, 시각, 요청 ID를 건드리지 않는다. 승자는 새 UUID와 기한, 기존 고정 요청 ID를 저장하고 시작 트랜잭션을 커밋한다. 기본 승인 기한은 재전달로 연장하지 않는다.

#### 3. 작업의 별도 경계

`P/repository/PaymentRecoveryRepository.java`의 `activateAttemptFromBuyer`는 실제 승자만 호출하도록 한다. WAITING_FOR_BUYER는 정상 재개하되 유효한 복구 lease를 지우지 않고 기존 PENDING의 예산을 반복 초기화하지 않는 조건을 시험한다. `resumeAttempt`의 APPLY 재개와 동일하다고 간주하지 않는다. `NEEDS_REVIEW`를 요청 한 번으로 모두 풀지 않는다.

#### 4. 호출·확정

`psp.completeApproval`은 트랜잭션 밖에서 호출한다. `providerRequest`, `phaseRequestId`가 만든 승인 ID를 유지하고 `finalizePhase`에 실제 토큰을 전한다. 현재 토큰, 단계, 요청 ID, providerOrderId와 terminal 여부를 같은 행 잠금에서 재검증한다.

다른 실행자가 차지했다면 아무 필드도 지우지 않는다. 시간만 경과했지만 토큰이 아직 같을 때는 현재 규칙대로 검증된 확정 증거만 수용하고, 모호하면 재대조한다.

`PAYMENT_PROVIDER_UNAVAILABLE`은 UNKNOWN, 입력 불일치는 기존 400이다. 검증 오류로 토큰이 남을 때는 자신의 토큰만 정리하고 저장한 금액, 통화나 확정 결과를 수정하지 않는다. 결과 저장이 실패했다면 점유를 별도 트랜잭션으로 해제하지 않는다.

#### 5. 만료 종결의 증거

`P/provider/paypal/PayPalPaymentProvider.java`의 `orderStatusResult`와 `P/dto/response/PaymentProviderResponse.java`에 내부 조회 근거를 명시한다.

예를 들어 `boolean awaitingBuyerConfirmed`는 주문과 금액, 통화가 일치하고 상태가 CREATED/SAVED/PAYER_ACTION_REQUIRED이며, 승인·매입 ID가 없는 **이번 GET**에서만 true다. 기존 생성자는 기본 false를 사용한다.

APPROVED 뒤 POST의 PENDING, 승인 객체 PENDING, 다른 실행자의 진행 응답도 false이며, 이 값을 공개 DTO에 넣지 않는다.

#### 6. 확인과 종결 사이 경합 제거

`resolveExpiredApproval`에서 단순 `reconcile`의 pending을 보고 두 번째 쓰기로 닫지 않는다. 만료 전용 모드로 동일 점유를 얻고, 자기 토큰으로 직접 확인한 결과를 `finalizePhase`에서 반영하는 한 트랜잭션 안에서만 구매자 기한과 근거를 재검사한다. 기한 경과, 미승인 확인, 이전 불명 없음, 로컬 승인/매입 ID 없음이 모두 참일 때만 `VOIDED`와 `markAttemptForApplication`을 함께 커밋한다. 아직 점유 중이면 현 상태만 반환한다. NULL 기한은 기존 sweep의 즉시 확인 후보로 두되 새로 명백한 근거 없이 닫지 않는다.

#### 7. 만료 후 불명 보전

만료된 AUTHORIZATION 점유를 인수할 때 기존 주문 ID가 있으면 미완료 송신 가능성을 가정해 재대조 전 `UNKNOWN`을 저장한다. 이전 불명, 미확인 승인 ID, 승인 POST의 PENDING을 단순 구매자 대기로 되돌리지 않는다. `UNKNOWN`을 유지한 채 조회 우선 복구로 보낸다. 더 강한 승인, 매입, 거절, 취소 증거가 없는 경우 자동 해제보다 검토가 낫다. 이 전이가 기존 소비자와 충돌하면 새 열부터 추가하지 말고 A3의 반례, 허용 상태를 ADR에서 먼저 정한다.

#### 8. 주문 반영

`A/service/PaymentRecoveryScheduler.java`에서는 점유 패자·미확정 결과 뒤 `reconcilePaymentOwner`가 같은 poll에서 승인 요청을 즉시 반복하는지 확인한다. 명시적 대기와 기술적 불명을 구분하고 후자는 기존 backoff로 보낸다. `O/CheckoutPaymentServiceImpl.java`의 원격 점유 → 매입, `O/OrderServiceImpl.java`의 주문별 대조와 취소 시 신규 매입 금지 규칙은 유지한다. 이 두 파일은 회귀가 입증될 때만 변경한다.

#### 9. 인터페이스·설정

[주문](../../Atlas-application/src/main/java/com/atlas/application/controller/order/OrderController.java) `GET /api/orders/{orderId}/payment/return?token=…`과 [checkout](../../Atlas-application/src/main/java/com/atlas/application/controller/order/BuyerCheckoutController.java) `GET /api/checkouts/{checkoutId}/payment/return?token=…`의 형식·상태 코드를 바꾸지 않는다. 기존 GET은 복귀 처리라 이미 부작용이 있다. 단순 상태 확인에는 기존 조회를 쓰고 반환 URL을 재시도 루프로 쓰지 않는다. 응답 형식, DB 스키마, Flyway, 운영 기본값 변경은 우선 0건이다.

## 검증 설계

### 격리된 두 JVM의 통합 시험 장치

[제공자 시험 원칙](../../load-tests/REAL_PROVIDER.md)상 결제 대역을 쓰는 부하, 장애 하네스는 폐기됐다. [이전 실행기](../../load-tests/multi-instance/run.sh)는 exit 2다. 되살리지 않는다. 이 과제의 대역은 **MockWebServer를 사용하는 프로토콜, 상태 계약 통합 시험에만** 둔다. 실제 네트워크 성능, 부하 검증은 N/A이며 실제 사업자 호출을 요구하는 추가 실험은 별도 의사결정 없이는 진행하지 않는다.

#### 1. 부모 장치와 시험 데이터베이스

`T/payment/ApprovalReentryProcessIntegrationTest.java`(신규)가 [SharedPostgresContainer](../../Atlas-application/src/test/java/com/atlas/support/SharedPostgresContainer.java)로 전용 PostgreSQL 18.6 DB 하나와 결제, 환율용 로컬 서버를 소유한다. [PayPalIntegrationTestSupport](../../Atlas-application/src/test/java/com/atlas/payment/PayPalIntegrationTestSupport.java) 452–465행의 테스트 설정과 [PaymentWorkflowCrashWindowIntegrationTest](../../Atlas-application/src/test/java/com/atlas/payment/PaymentWorkflowCrashWindowIntegrationTest.java)의 `reservedCheckout`, `reservedCampaignOrder`를 참고한다. 서버를 JVM마다 따로 띄우면 중복 효과를 판정하지 못하므로 대역 기록은 부모 하나에만 둔다.

#### 2. 전용 자식 클래스와 두 프로세스

`Atlas-application/build.gradle`에 시험 전용으로 `ATLAS_AUTH_1342_OUT`이 설정된 경우에만 `test`의 `systemProperty 'atlas.auth1342.classpath', sourceSets.test.runtimeClasspath.asPath`를 넘긴다. `T/payment/ApprovalReentryNode.java`(신규)는 이 classpath로 실행하는 시험 전용 자식 진입점이다. `ProcessBuilder`로 JDK 25의 서로 다른 PID 두 개를 띄워 각각 `AtlasApplication`, `server.address=127.0.0.1`, `server.port=0`, 동일 DB, 고정된 테스트 FX, 같은 시험용 서명 설정을 사용한다. 첫 노드의 초기화 완료 후 둘째를 시작한다. 준비 신호와 PID, 포트, 빌드 해시를 확인한다. 자식에는 필요한 시험값만 전달하고 `.env.local`과 실제 자격 증명은 읽지 않는다. 부모의 시스템 프로퍼티와 `@DynamicPropertySource`는 자식에 자동 전달되지 않는다. 자식의 `spring.config.location`에 `Atlas-application/src/main/resources/`의 절대 `file:` URI를 주어 [시험 YAML](../../Atlas-application/src/test/resources/application.yml)이 기본 설정을 가리지 않게 한다. `PayPalIntegrationTestSupport.paypalTestProperties` 452행을 기준으로 `atlas.payment.provider=paypal`, `atlas.payment.paypal.base-url`, `atlas.payment.bok-ecos.base-url`, 공개 기준 주소, 시험 전용 자격값, 시험 DB를 각 자식에 명시한다. 현지 재고가 필요한 주 시험은 `atlas.order-inventory-reservation.enabled=false`로 고정하고 원격 예약 회귀는 별도 시험으로 둔다.

#### 3. 루프백과 스케줄 격리

결제 API, capture override, 환율, 토큰 주소 모두 시험 서버인지 시작 전에 검증한다. `atlas.payment.paypal.local-proxy-enabled=true`는 테스트 프로필 안에서만 사용한다. 외부 호스트 또는 예상하지 않은 경로가 하나라도 나타나면 실패로 멈춘다. 서버가 기동되지 않아도 기본 Sandbox로 대체하지 않는다. 정상 비교는 양쪽 복구 worker와 webhook retry off, 만료 시험은 B에서만 worker를 켜고 자동 poll과 테스트의 명시적 poll을 중복 실행하지 않는다.

#### 4. 대역과 효과 기록

`T/payment/ApprovalScenarioDispatcher.java`(신규)는 주문별 상태와 요청별 최초 결과를 분리해 저장한다. 주문 생성 → 구매자 승인 설정 → 주문 GET → 승인 POST → 매입 POST/void를 기록한다. 승인 처리 전 차단, 효과 기록 후 응답 폐기, 낡은 응답 반환을 각각 별개 단계로 제어한다. **수신할 때마다** 호출 수를 증가시키고, 효과는 `(operation, PayPal-Request-Id)`로 원자적으로 한 번 기록한 뒤 주문별 고유 승인, 매입 ID 수도 별도로 센다. 다른 키가 같은 주문에 들어오면 대역이 덮지 않고 위반으로 남긴다. 대역 자체의 검증은 동일/다른 키와 누락 요청을 가진 대조 입력으로 먼저 한다.

#### 5. 준비 데이터와 중첩 판정

판매자 1명, SKU 재고 120, 수량 1, 단가 17,200원, 동일 환율 스냅샷으로 100개의 독립 checkout을 준비한다(추정). 하나씩 결제 제출 → APPROVED 설정 → 동일 반환 요청 두 개를 시작 barrier로 각 노드에 하나씩 전송한다. 두 번째 요청이 제공자에 꼭 도달해야 풀리는 barrier를 쓰면 후보 B에서 영원히 기다린다. 대신 수신 시각과 첫 호출 종료 전 **다른 노드의 컨트롤러 진입**을 확인한다. 지연은 승인 50ms, 매입 80ms로 맞춘다. 단독 반환과 두 요청의 같은 JVM 집중은 별도 대조군이다.

#### 6. 자식 종료와 기한 경계

격리된 프로세스 중단은 부모가 직접 생성하고 PID와 식별자를 확인한 시험 자식만 대상으로 한다. 빠른 경계 시험에서는 전용 DB의 단일 합성 시도에만 기한을 이동한다. 실제 41초, 60초 기한을 기다리는 시험을 최소 한 번 별도 수행한다. 일반 프로세스, 기존 컨테이너, 볼륨 정리는 하지 않는다.

### 정상·경계·실패 시나리오

| ID | 핵심 불변식 |
|---|---|
| T0 정상·재방문 | 효과와 분개 각 1회, 재방문 추가 변경 0건 |
| T1 중첩 | 승인 POST ID당 1회, 각 대상의 최종 완료 |
| T2 복귀와 worker | 경합 중 추가 POST, 오종결, 조기 해제, 예산 변경 0건 |
| T3 기한 경계 | 기한 이후 직접 확인, 승인 ID 보유 건과 불명 건 해제 금지 |
| T4 응답 유실 | 이미 확인한 승인 재실행 금지, 불명 중 원장·재고 완료 0건 |
| T5 소유권 인수 | 토큰 교체 후 낡은 응답의 쓰기 및 새 토큰 삭제 0건 |
| T6 프로세스 종료·재기동 | 초기 두 경계의 조회 우선 복구, 매입 커밋 후에는 APPLY만 실행 |
| T7 취소·만료 | 이미 매입한 건의 미승인 종결 금지 |
| T8 불일치·부분 실패 | 불일치로 완료 금지, 저장 실패는 기존 작업으로 복구 |
| T9 집중·재전달 | 확정 상태 역전 0건, 거절과 미도달은 별도 기록 |
| T10 원격 재고 | 원격 점유 후 매입, 거절과 불명은 별도 분기 |
| T11 교체 경계 | 동종 결과만 정량 판정에 사용, 혼합 버전 호출 보장 제외 |

시나리오마다 입력과 기대 결과, 관찰 항목을 아래에 기록한다.

#### T0 정상·재방문

**입력과 주입:** checkout 1개와 캠페인 주문 1개를 별개로 제출 → 각 복귀 → 완료 후 재방문

**기대 결과와 불변식:** 각 승인·매입 효과와 분개 1회, 재방문 추가 변경 0

**관찰:** 조회/승인/매입/취소 호출별 합계와 사업 상태

#### T1 중첩

**입력과 주입:** 같은 APPROVED 주문에 A·B 동시 복귀, 반대 선행도 실행 → 5초 후 재대사

**기대 결과와 불변식:** 후보는 ID당 승인 POST 1회, 별개 모든 ID 완료. 패자의 진행 응답을 실패·완료로 잘못 계수하지 않는다.

**관찰:** 각 ID의 0/1/2회 이상 빈도, 두 요청 종료와 최종 확정 시간

#### T2 복귀와 worker

**입력과 주입:** A가 외부 응답 대기 → B가 기한 만료 sweep·중복 복귀 → A 응답

**기대 결과와 불변식:** 살아 있는 호출 점유를 건드리지 않는다. B의 추가 POST, VOIDED, 잘못된 재고 해제 0. 재활성화로 작업 임차권, 예산 변경 0

**관찰:** 행 잠금 NOWAIT 별도 연결 확인, 작업 토큰, 시도 수, 다음 시각

#### T3 기한 경계

**입력과 주입:** 구매자 기한 −1µs/정각/+1µs, NULL 각각에서 미승인, 승인 완료, 승인 객체 PENDING을 대조

**기대 결과와 불변식:** 기한 전 미승인 대기. 정각부터 직접 미승인 확인 시에만 안전 종결. 승인 ID 있는 PENDING·UNKNOWN은 해제 금지

**관찰:** 마지막 GET의 실제 상태와 근거, 주문, 재고, 작업 단계

#### T4 응답 유실

**입력과 주입:** 승인 효과 저장 후 연결 종료 또는 읽기 제한 초과 → 같은 요청 ID로 대조 → GET에 이미 승인된 결과/아직 APPROVED 두 경우

**기대 결과와 불변식:** 전자는 재승인하지 않는다. 후자는 안정된 동일 ID의 재시도만 허용한다. 중복 효과 0, 불명 중 원장·재고 완료 0

**관찰:** 변경 호출 수와 고유 효과 수, 상태 조회가 먼저인지, UNKNOWN 체류 시간

#### T5 소유권 인수

**입력과 주입:** A 응답 보류 → 점유 만료 −1µs/정각/+1µs 판정 → B 재획득·확정 → 낡은 A 응답 또는 예외 도착

**기대 결과와 불변식:** 유효 중 인수 금지. 만료 후 토큰 교체 시 A의 쓰기·B 토큰 삭제 0. 시간만 경과하고 교체 전인 경우 별도 관찰

**관찰:** 이전·새 토큰을 익명 순번으로, stale 응답 차단 수와 마지막 상태

#### T6 프로세스 종료·재기동

**입력과 주입:** 시작 커밋 직후 / 승인 처리 후 결과 커밋 전 / 매입 커밋 후 주문 적용 전에 A 종료 → B 인수 → A 재기동

**기대 결과와 불변식:** 첫 두 경우 조회 우선, 마지막은 APPLY만 수행한다. 재기동 후 기존 작업을 다시 확인해도 중복 효과·분개 0

**관찰:** 복구 지연, 작업 단계, 미소유 중복 완료 0

#### T7 취소·만료

**입력과 주입:** 승인 중 취소 요청 → 승인 확인 후 취소 대조. 별도로 기한 전후 승인 거절·기존 매입 ID 보유 응답 입력

**기대 결과와 불변식:** 신규 매입은 차단하고, 활성 승인은 취소를 확인한 뒤 정리한다. 이미 매입한 건을 미승인으로 보거나 만료 거절 문자열만으로 종결하지 않는다.

**관찰:** void 호출, 매입 ID, 취소 의사, 재고 반환 순서

#### T8 불일치·부분 실패

**입력과 주입:** 다른 주문 토큰, 금액 1센트 오차, 통화 오류, 잘못된 응답, 결과 저장 롤백, 계속 불명인 조회를 각각 입력

**기대 결과와 불변식:** 소유자 불일치는 400, 호출 0. 불일치는 완료하지 않는다. 저장 실패 시 기존 시도, 작업으로 복구한다. 예산 소진 후 NEEDS_REVIEW와 사유가 남는다.

**관찰:** 400/5xx, 새로운 요청 ID 수, 최종 이유, 재고 보존·검토 대기 수

#### T9 집중·재전달

**입력과 주입:** 같은 ID에 2, 8, 20개 동시 반환을 한 JVM 또는 양쪽으로 분배. 1개씩인 100개 ID와 구분

**기대 결과와 불변식:** 확정 상태 역전 0. 거절, 미도달, 중복 호출, 진행 반환을 구분하고 누락을 성공으로 보지 않는다.

**관찰:** 요청 대기 p95/p99, 스레드·풀 대기, 중복 제거된 효과

#### T10 원격 재고

**입력과 주입:** [기존 원격 예약 시험](../../Atlas-application/src/test/java/com/atlas/order/RemoteReservationCheckoutIntegrationTest.java) 327행 이하의 정상 점유, 만료 거절, 결과 불명을 복귀와 겹친다.

**기대 결과와 불변식:** 정상은 점유 후 매입, 거절은 매입 없이 승인 취소, 불명은 재고를 풀지 않고 같은 예약을 대조한다.

**관찰:** 위치별 점유 결과, 매입 순서, 재고, 쿠폰, 분개 대조

#### T11 교체 경계

**입력과 주입:** 동일 후보의 새 노드 기동 전후에 복귀·작업 재전달. 기존 방식과 섞은 시험은 별도 표시

**기대 결과와 불변식:** 동종 후보의 결과만 호출 1회 판정에 쓴다. 구형 노드가 섞이면 효과·상태 보존을 보되 호출 수 보장 제외

**관찰:** 버전, 역할, 인수 시각과 최종 미확정 수

시간 판정은 `Clock` 주입 및 결정적 비교식 단위 시험과 실제 DB 계약 시험을 나눈다. DB 시각이 계속 움직이는 동안 기한과 정확히 1µs 차이를 통신으로 맞췄다고 주장하지 않는다. 행 잠금 대기 검사는 별도 연결로 같은 행의 `FOR UPDATE NOWAIT`를 시도해 즉시 롤백한다. 대역의 대기 해제는 finally에서 보장한다.

### 기준선(Baseline)·측정·합격 판정

#### 추정 설계

시드 1342, 같은 SHA에서 시험 장치만 추가한 A와 점유를 적용한 B를 비교한다. 한 조건 안의 두 JVM은 동일 빌드다. 10건 웜업 제외, 각 100건 × 4쌍, 순서 AB/BA/BA/AB. 주문별 입력, 지연, 환율, 연결 풀, 부하 차단 설정, 조회 주기와 CPU·메모리 제한을 고정한다. 매번 전용 초기 DB를 새로 준비한다. 장애 시험은 정상 수치에 합치지 않고 각 경계 10회(추정)와 실제 기한 1회를 별도로 기록한다.

#### 분모

기대 키는 `UUID.nameUUIDFromBytes((attemptId + ":authorize").getBytes(UTF_8))`로 계산하고 매입은 `":capture"`를 쓴다. 기대 ID 전체를 왼쪽에 놓고 수신 기록을 대조한다. `중복률 = 2회 이상 승인 POST를 받은 기대 ID 수 / 전체 승인 대상 ID 수`, `초과 호출 = Σmax(실제 호출-1,0)`. 미호출, 기대 밖 ID, 다른 payload도 따로 센다. 요청 200개가 성공한 것이 아니라 100개 결제가 각 한 번 완료됐는지 본다.

#### 시간축

부모의 단조 시계로 시작→첫 응답, 두 응답 완료, 주문, 결제, 원장 모두 일치한 최초 관찰까지를 각각 집계한다. 정상 정착 5초, 장애 해소 후 120초(추정: 작업 점유 60초와 호출 점유 41초, 재확인 여유 19초를 둔 단발 장애 예산)까지 100ms 간격으로 읽는다. 미수렴은 별도 분모와 하한값으로 보고하며 성공 분포에서 조용히 버리지 않는다. 지속 장애는 120초 내 강제 실패 처리하지 않는다. 격리 시험에서만 축소 예산을 사용해 NEEDS_REVIEW를 확인하고 원래 24시간을 검증했다고 쓰지 않는다.

#### 채택 기준(추정)

모든 정상 반복에서 승인 변경 100/100, 승인, 매입 효과, 매입 분개 ID당 각 1건, 미확정 0. 두 응답과 최종 완료 p95, p99가 기준선보다 10% 넘게 나빠지면 보류한다. 이를 판정할 때 100건의 p99가 극단치 한두 건이라는 한계를 적고 회차별 값과 합산 분포를 같이 제시한다. 장애 후 복구 가능한 모든 표본은 120초 내 수렴하고 금전, 재고 불변식은 단 1건도 깨지면 안 된다.

#### 교란·반증

같은 입력의 A, B 양쪽 모두에서 첫 호출 종료 전 상대 노드 컨트롤러 진입을 확인해야 유효한 중첩이다. 각 쌍에서 유효한 중첩 100건을 채울 때까지 미중첩 입력을 새 격리 상태에서 양쪽 모두 동일하게 재실행한다. 보충은 원래 100건당 최대 100쌍(추정)으로 제한하고 그래도 모자라면 해당 회차는 불충분이다. 최초 시도 수, 미중첩 수, 보충 수, 실패를 모두 보존한다. 중복 효과, 검증 오류를 제외하거나 성공할 때까지 반복하지 않는다. 두 요청 중 하나라도 앱에 도달하지 못했거나 노드가 동일 PID거나 자동 복구가 정상 시험에 섞인 실행은 오염으로 표시한다. 노드 재사용, OAuth, FX 캐시 온도, GC, 풀 대기, 시간차와 실제 매입 지연 분포를 보관한다. A에서 중복이 없거나 p99 표본이 부족하면 절감 수치를 쓰지 않는다.

아래는 **시험 전용 DB에서 거래 정착 뒤** 확인할 매입 분개 대조다. 합성 입력 manifest의 ID 수와 결과 행 수를 대조하여 결제 행 자체의 누락도 잡는다. 주문별 재고, 쿠폰, 작업 완료는 별도의 서비스 조회와 대역 효과 장부까지 대조한다.

```sql
SELECT a.attempt_id, a.state, a.payment_phase, a.authorization_active,
       a.total_won, COUNT(j.journal_id) AS postings, COALESCE(SUM(j.gross_amount_won),0) AS posted_won,
       a.provider_call_claim_token IS NOT NULL AS still_claimed
  FROM payment_attempt a
  LEFT JOIN settlement_journal j ON j.source_attempt_id = a.attempt_id
 GROUP BY a.attempt_id, a.state, a.payment_phase, a.authorization_active, a.total_won,
          a.provider_call_claim_token
 ORDER BY a.attempt_id;
```

### 실행할 명령과 증거

이 worktree에서 JDK 25와 Docker를 사용한다. 아래 명령은 **미실행**이다. 기존 빌드와 테스트는 실제 경로·클래스를 확인한 것만 적었다. `bootJar`는 빌드만 하고 기본 설정으로 실행하지 않는다.

```sh
unset ATLAS_TEST_SHARD REAL_SANDBOX_OPT_IN PAYPAL_BASE_URL PAYPAL_CLIENT_ID PAYPAL_CLIENT_SECRET PAYPAL_WEBHOOK_ID BOK_ECOS_API_KEY ATLAS_PAYPAL_CAPTURE_BASE_URL
export ATLAS_TEST_FORKS=1
git rev-parse HEAD
java -version
docker version
./gradlew :Atlas-payment:classes :Atlas-application:bootJar
./gradlew :Atlas-payment:test --tests 'com.atlas.payment.provider.paypal.PayPalPaymentProviderTest*' --tests 'com.atlas.payment.model.PaymentStateTest'
./gradlew :Atlas-application:test --rerun-tasks --tests 'com.atlas.payment.CrossInstancePaymentRaceTest' --tests 'com.atlas.payment.PaymentLifecycleIntegrationTest' --tests 'com.atlas.payment.PaymentWorkflowCrashWindowIntegrationTest' --tests 'com.atlas.payment.PayPalDefinitiveRejectionIntegrationTest' --tests 'com.atlas.order.RemoteReservationCheckoutIntegrationTest'
```

[EXP-227의 격리 절차](../03-experiments/EXP-227-approval-reentry.md#검증-장치와-실행-계획)로 A, B 빌드별 같은 명령을 수행한다. 장치는 `ATLAS_AUTH_1342_OUT`이 없을 때 장시간 시험을 건너뛰되 기본 단위, 통합 회귀는 항상 실행한다. Gradle 보고서의 skipped를 통과로 계산하지 않는다.

```sh
: "${ATLAS_LOCAL:?Set the ignored output directory inside this worktree}"
out="$ATLAS_LOCAL/out/issue-1342/$(git rev-parse --short HEAD)-$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$out"
ATLAS_AUTH_1342_OUT="$out" ./gradlew :Atlas-application:test --rerun-tasks --tests 'com.atlas.payment.ApprovalReentryProcessIntegrationTest'
./gradlew :Atlas-application:test --tests 'com.atlas.ModularDataOwnershipTest' --tests 'com.atlas.ModuleBoundaryTest'
./gradlew check
```

필수 산출물은 `manifest.json`(빌드, 변경 파일 해시, 시드, 프로세스, 설정), `requests.ndjson`(익명 시도 순번, 역할, 단계, 수신, 응답 시간), `effects.csv`, `states.csv`, `recovery.csv`, 테스트 XML이다. 비교 스크립트나 시험 assertion이 빈 결과, 누락 ID, 다른 키를 실패 처리해야 한다. 비밀값, 서명, 토큰, 콜백 URL 원문, 실제 계정, 개인정보는 기록하지 않는다.

## 위험·후속 작업

### 운영 위험과 대응

#### 난이도 상, 금전·재고 위험

점유는 이미 보내고 늦게 응답한 외부 호출을 취소하지 못한다. ID 재사용, 조회 증거, 최신 실행자만 쓰게 하는 fencing(만료된 점유자의 쓰기 차단)이 모두 필요하다. 거절만 보고 매입이 없다고 추정하지 않는다. [기존 대역 시험](../../Atlas-application/src/test/java/com/atlas/payment/PaymentLifecycleIntegrationTest.java)과 [정합성 SQL](../../Atlas-settlement/src/main/resources/ledger-audit/ledger-audit.sql)의 `CAPTURE_JOURNAL_ATTEMPT_AMOUNT_MISMATCH`를 함께 본다.

#### 관찰(제안)

`atlas.payment.approval.dispatch{path,outcome}`, `atlas.payment.approval.claim{result}`, `atlas.payment.approval.settle`, stale 응답 거절, 미확정 체류를 수집한다. 기존 `atlas.queue.claim.duration`은 작업 점유 시간이지 승인 시간이 아니다. 로그, 트레이스는 복귀→점유→외부 조회/변경→확정→주문 반영을 익명 연관 ID로 연결한다. 중복 효과, 미승인 오판 1건은 즉시 중단, 정상 중첩의 중복 POST 또는 120초 초과는 조사 대상으로 남긴다.

#### 복구·롤백

신규 후보 진입을 멈추고 진행 중 점유와 작업, 대역의 최초 효과를 보전한다. 최신 주문, 승인, 매입 조회 → 금액, 통화와 원장, 재고 확인 → 기존 복구 작업으로 미적용 결과만 반영한다. 모호한 건은 NEEDS_REVIEW로 남기고 수동 결제, 환불, 테이블 수정, 전체 점유 삭제를 하지 않는다. A로 복귀할 때는 진행 중 응답과 인수 여부부터 확인하고, 기한 초과가 곧 미실행이라는 전제를 두지 않는다. 이전 버전 혼합 시 정상 호출 1회 주장은 철회한다.

#### 선후 관계

[#1337](https://github.com/Neo1228/ATLAS/issues/1337)은 배포 중 종료, 인수가 변수다. 이 과제와 대역 기록 형식, 시간축, 복구 클래스는 공유 가능하지만 정상 중첩 반복에 재배포를 섞지 않는다. #1337의 시험 전용 `PaymentDrainProcessIntegrationTest`와 `PaymentDrainNode`(각각 제안명)가 먼저 들어오면 공통 dispatcher, classpath 설정의 중복을 피하고, 어느 쪽이 먼저든 신규 노드를 다른 쪽 실행 조건에 의존시키지 않는다. [#1344](https://github.com/Neo1228/ATLAS/issues/1344)는 새 결제의 환율 유효성을 다루고, 이 작업은 이미 저장한 환율을 유지한다. [#1343](https://github.com/Neo1228/ATLAS/issues/1343)과는 원장 대조 항목만 공유하며 부하 실험을 동시에 돌리지 않는다.

필수 선행 구현은 없다.

### 미결(Open question)

#### 1. 진행 상태를 받은 호출자의 동작

중복 반환을 받은 호출자가 현재 진행 상태를 처리할 수 있는가? 처리하지 못한다면 1회 제한 재조회 비용만 별도 비교하며 무한 대기는 허용하지 않는다.

#### 2. 외부 상태가 계속 불명일 때의 종결 근거

만료 후에도 외부가 승인 상태를 확정하지 못할 때 자동 종결에 충분한 증거는 무엇인가? 증거가 없다면 불명으로 유지하고 검토한다.

#### 3. 만료 점유의 UNKNOWN 전이

과거 점유 만료를 UNKNOWN으로 기록하는 변경이 기존 주문·복구 소비자에게 어떤 영향을 주는가? 계약 회귀가 있으면 내부 증거 보존 방식을 별도 ADR로 결정한다.

### 완료 조건 체크리스트

- [ ] T0–T11의 승인, 매입, 조회, 대역 효과, 분개를 각각 검증하고 외부 요청 0건 확인
- [ ] 기존 시험과 신규 두 프로세스 시험의 PID, 호스트, 회차, 시드, 표본과 중첩 증거 보관
- [ ] 유효 점유와 만료 점유, 기한 전후, 늦은 응답, 조회 불명, 취소와 원격 예약, 복구와 롤백 결과 대조
- [ ] [변경 증거 기준](../00-governance/change-evidence-standard.md)에 따른 [EXP-227](../03-experiments/EXP-227-approval-reentry.md) 전후 분포, 반례, 한계 기록 및 [운영 가이드](../operations-guide.md)와 [PR 서식](../../.github/PULL_REQUEST_TEMPLATE.md)의 추적 연결

## 구현 대조와 검증 상태

| 항목 | 구현 파일·경계 | 미확인 |
|---|---|---|
| T0, T1, T9, T11 | `ApprovalReentryProcessIntegrationTest`: 두 PID의 복귀와 정착 대조, 캠페인 주문 `CrossInstancePaymentRaceTest`, 동일 빌드 재기동, 재전달 | 혼합 버전 제외 |
| T2, T5 | `CrossInstancePaymentRaceTest`: 두 독립 락으로 승자/패자, `FOR UPDATE NOWAIT`, 동일 작업 lease와 예산, 만료 인수 뒤 늦은 성공, 오류, 미인수 늦은 확정. `PaymentRecoveryIntegrationTest`: 오래된 대기 판정과 새 작업 lease | DB 회귀 및 B 중첩 12건 확인, A/B 분포 미측정 |
| T3, T4, T8 | `ApprovalWindowTest`의 ±1µs/정각/NULL, 사업자 응답과 저장 실패 테스트 | PostgreSQL, 단위 시험 실행, 혼합 버전 미검증 |
| T6 | `ApprovalReentryNode`, `ApprovalNodeProcess`, `ApprovalScenarioDispatcher`. 시작 커밋 뒤 첫 GET 응답 전(승인 POST 전), 승인 효과 뒤 응답 전, 매입 커밋 뒤 owner 적용 전을 구분. B에서만 worker를 수동 poll. 합성 행만 시간을 이동하는 50건과 실제 시간 1건 계획 | 프로세스 종료 3건 포함 장애 5건 확인, 전체 반복, 실시간 기한 미실행 |
| T7, T10 | `CrossInstancePaymentRaceTest`의 동시 취소/매입 펜스, `PayPalDefinitiveRejectionIntegrationTest`의 취소, 만료 근거, `RemoteReservationCheckoutIntegrationTest`의 원격 claim 중 중첩 복귀(정상/만료/불명) | 실사업자 및 쿠폰 사용 중첩 미검증 |

### 계획과 구현의 차이

- **매입 근거:** `PaymentRequest`의 내부 매입 ID 추가, 저장한 매입을 옛 주문 상태로 덮지 않도록 제한
- **조회 근거:** `PayPalRestClient`에서 빈 자원과 비정상 배열 구분, 기존 승인이 생긴 뒤 빈 주문을 반환하던 시험 입력 보정
- **중단 인수:** `canResumeInterruptedApproval`의 작업 lease와 외부 호출 점유를 별도 검사, 30분 구매자 기한과 무관한 복구
- **격리:** `stageApprovalReentryNode`로 복사한 전용 시작 클래스와 main 런타임만 사용, 시험 설정의 운영 빈 덮어쓰기 방지
- **공통 점유:** 안전 가드에 새 기능 플래그와 스키마 변경 0건, 배포·성능 채택은 [EXP-227](../03-experiments/EXP-227-approval-reentry.md) 판정 전까지 보류
- **장애 증거:** T6의 첫 경계를 시작 커밋 뒤 최초 조회 수신으로 관찰, 승인 변경 송신 전 중단 확인
- **관측:** 상태 태그와 시험의 익명 순번 사용, 분산 추적과 민감 거래 로그 추가 0건

응답 유실 당시 받아둔 승인 ID가 없고 다시 조회한 주문이 APPROVED이면 같은 키로 후속 요청할 수 있다. 승인 ID가 이미 확인됐다면 해당 리소스부터 대조한다. 상태를 변경하는 인수는 결제 시도 행의 락을 잡고 다시 판단한다.

### 충돌 가능 경계와 검증 현황

- **#1334:** `PayPalRestClient` 변경 가능 파일 중첩, 조회 응답 파싱과 시간 제한의 계약 대조 대상
- **#1337:** `Atlas-application/build.gradle` 및 결제 복구 경계 중첩, 별도 시험 설정 키와 타입 유지
- **#1343:** 매입 분개 대조 기준 공유, 실험의 동시 실행 금지
- **#1344:** 신규 FX 스냅샷과 승인 점유의 통합 검토 필요, 저장 금액과 통화 유지

#### #1344 결합 순서와 승인 불변식

기준선에서 `performPhase`는 외부 주문 ID가 없는 승인 단계에만 `ensureFxSnapshot`을 먼저 호출한다. #1344가 환율 사용 기한을 보강해도 이 순서를 바꾸면 안 된다. 환율 조회를 승인 점유 이후로 미루면 느린 조회가 외부 호출의 점유 시간을 소비한다. 저장된 스냅샷에도 새 환율 기한을 강제하면 이미 주문을 열어 둔 결제의 승인과 복구까지 멈춘다.

- **최초 고정:** 트랜잭션 밖에서 환율 조회, 행 락 안에서 단계, 외부 주문, 총액, 값 존재 여부와 사용 기한 재판정
- **기한 경과:** 값 저장과 승인 점유 이전에 종료, 외부 결제 요청 0건
- **이미 고정된 값:** 동일한 원화와 저장 USD 센트, 통화 사용, 재조회, 스냅샷 재작성 금지
- **승인 실행권:** 값 고정 다음 `reservePhase`·`claimLocked`, 커밋 다음 사업자 호출, `finalizePhase`의 토큰 검증 유지
- **검증 조합:** #1344의 잠금 대기 중 기한 만료 + #1342의 중복 복귀, 만료 인수, 결과 저장 롤백 회귀

이슈 #1344의 구현 `36553780`은 `requireInitialAttempt`로 새 시도만 제한하며, 행 락 안에서 `saveAndFlush` 전후에 `prepared.requireValid`를 호출한다. 이미 저장한 값은 그보다 먼저 `Snapshot.REUSED`로 반환한다. #1342와 합치면 이 경계 뒤에 승인 점유를 저장해야 하며, 결합한 빌드의 실행 결과는 없다.

결합 리뷰에서 #1344의 테스트를 고칠 때 새 환율로 재계산한 값을 승인 결과의 정답으로 쓰지 않는다. 주문 생성 응답 유실로 외부 주문 ID가 비어 있어도 이미 고정한 값이 있으면 같은 금액과 요청 ID로 복구한다.

#### 보호 브랜치 환불 변경의 별도 통합

`9e7144e5`는 같은 `PaymentServiceImpl`의 owner 락 범위와 복귀·만료 처리를 수정한다. #1342는 이 변경을 포함하지 않는다. 텍스트 충돌이 없어도 기존 복귀 또는 만료 구현을 채택하면 증거 확인과 종결이 분리될 위험이 있다. 환불의 `V68`과 `PaymentRefunds`는 별개 변경으로 대조한다.

- **보존 대상:** #1342의 유효 토큰, 단계, 요청 ID, 사업자 주문 대조와 만료 판정의 단일 결과 트랜잭션
- **재검증:** owner 락 범위가 달라진 최종 코드에서 복귀, 취소, 만료 인수와 환불 인수, 콜백 중첩 회귀
- **제외:** 보호 브랜치의 마이그레이션 편입, 환불 계약 변경, 결합 결과 주장

### 로컬 검증 명령과 결과

아래 명령을 2026-12-16에 두 번 실행했다. 첫 실행은 테스트 소스의 `Map` import 누락으로 exit 1이었다. import만 추가해 다시 실행한 결과 exit 0이었다. JUnit XML 기준 15 suite 94건에서 실패, 오류, 건너뜀은 0건이다.

```sh
: "${JAVA_HOME:?Set JAVA_HOME to JDK 25}"
export PATH="$JAVA_HOME/bin:$PATH" ATLAS_TEST_FORKS=1
unset ATLAS_TEST_SHARD ATLAS_AUTH_1342_OUT ATLAS_AUTH_1342_VARIANT ATLAS_AUTH_1342_MODE
unset REAL_SANDBOX_OPT_IN PAYPAL_BASE_URL PAYPAL_CLIENT_ID PAYPAL_CLIENT_SECRET PAYPAL_WEBHOOK_ID
unset BOK_ECOS_API_KEY ATLAS_PAYPAL_CAPTURE_BASE_URL
java -version
./gradlew --offline --no-daemon --no-watch-fs --max-workers=2 \
  :Atlas-application:bootJar :Atlas-payment:checkstyleMain :Atlas-payment:checkstyleTest \
  :Atlas-application:checkstyleMain :Atlas-application:checkstyleTest \
  :Atlas-payment:test --tests 'com.atlas.payment.provider.paypal.PayPalPaymentProviderTest*' \
    --tests 'com.atlas.payment.provider.paypal.PayPalRestClientFailureTest*' \
    --tests 'com.atlas.payment.provider.paypal.PayPalRejectionReplayTest*' \
    --tests 'com.atlas.payment.service.impl.ApprovalWindowTest' \
  :Atlas-application:test --tests 'com.atlas.application.service.PaymentRecoverySchedulerTest*' \
    --tests 'com.atlas.payment.ApprovalReentryProcessIntegrationTest.fixtureKeepsUnaggregatedCallsAndRejectsMissingChangedAndDifferentKeys' \
    --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.ModularDataOwnershipTest' \
    --tests 'com.atlas.ServiceLayerBoundaryTest'
```

- **결제:** PayPal 로컬 계약과 승인 기한 경계, 8 suite 54건
- **애플리케이션:** 복구 scheduler와 대역 장부 제어, 모듈 경계 및 테이블 소유권, 7 suite 40건
- **산출물:** `Atlas-application/build/libs/Atlas-application.jar`, 두 모듈의 `build/test-results/test` XML

`env -u ATLAS_MEASURE_NO_DOCKER -u ATLAS_GUARD_PATTERN -u ATLAS_MEASURE_PREFIX -u ATLAS_GUARD_FAKE_CONTAINERS bash ../../../.omp/scripts/measure-lock.sh guard issue-1342-verify`는 다른 소유자의 Testcontainers를 확인하고 exit 6을 반환했다. 잠금 재획득, 정리, 스택 시작은 하지 않았다.

별도 격리 실행에서 [EXP-227](../03-experiments/EXP-227-approval-reentry.md)의 PostgreSQL 회귀와 후보 B 두 프로세스 검증을 보강했다. 전용 로컬 PostgreSQL 18.6은 Flyway V67까지 적용했으며, 결제·환율은 루프백 대역만 사용했다.

```sh
# 격리 측정 잠금·guard 통과 후, 이 작업에만 붙인 고유 레이블을 사용한다.
: "${ATLAS_TEST_LOOPBACK_SCOPE:?Set the verified owner label}"
export ATLAS_TEST_LOOPBACK_SCOPE ATLAS_TEST_FORKS=1 TESTCONTAINERS_HOST_OVERRIDE=127.0.0.1
./gradlew --offline --no-daemon --no-watch-fs --max-workers=2 \
  :Atlas-payment:checkstyleMain :Atlas-application:checkstyleTest :Atlas-application:test \
  --tests 'com.atlas.payment.CrossInstancePaymentRaceTest' \
  --tests 'com.atlas.payment.PaymentApprovalAbandonmentIntegrationTest' \
  --tests 'com.atlas.payment.PaymentRecoveryIntegrationTest' \
  --tests 'com.atlas.payment.PaymentLifecycleIntegrationTest*' \
  --tests 'com.atlas.payment.PaymentWorkflowCrashWindowIntegrationTest' \
  --tests 'com.atlas.payment.PayPalDefinitiveRejectionIntegrationTest' \
  --tests 'com.atlas.order.RemoteReservationCheckoutIntegrationTest.repeatedReturnWhileRemoteClaimIsOpenNeverCapturesAheadOfStock'

# 두 명령에는 서로 다른 작업트리 내부의 빈 출력 디렉터리를 지정한다.
: "${ATLAS_AUTH_1342_CONTRACT_OUT:?Set the existing contract output directory}"
unset ATLAS_AUTH_1342_OBSERVE
export ATLAS_AUTH_1342_OUT="$ATLAS_AUTH_1342_CONTRACT_OUT" ATLAS_AUTH_1342_VARIANT=B ATLAS_AUTH_1342_MODE=contract
./gradlew --offline --no-daemon --no-watch-fs --max-workers=2 :Atlas-application:test \
  --tests 'com.atlas.payment.ApprovalReentryProcessIntegrationTest.independentNodesObserveExactlyOneBusinessEffectPerExpectedAttempt'

: "${ATLAS_AUTH_1342_FAULT_OUT:?Set the existing fault output directory}"
export ATLAS_AUTH_1342_OUT="$ATLAS_AUTH_1342_FAULT_OUT" ATLAS_AUTH_1342_MODE=fault-smoke
./gradlew --offline --no-daemon --no-watch-fs --max-workers=2 \
  :Atlas-application:bootJar :Atlas-application:checkstyleTest :Atlas-application:test \
  --tests 'com.atlas.payment.ApprovalReentryProcessIntegrationTest.independentNodesObserveExactlyOneBusinessEffectPerExpectedAttempt'
```

- **시계:** 구매자 기한 판정은 애플리케이션 시각 사용, 작업 가용 시각과 재시도 창은 DB 시계 사용
- **첫 DB 회귀:** 52건 중 2건 실패, 애플리케이션 시각이 DB 시각보다 앞선 경우의 점유 지연
- **보정 뒤 DB 회귀:** 53건 성공, 앱 시각 +30초 회귀 포함
- **후보 B 두 JVM:** 22건 정착, 서로 다른 JVM 유효 중첩 12건, 승인, 매입, 분개 시도당 각 1건
- **후보 B 장애:** 프로세스 종료, 응답 단절, 한 차례 조회 불일치 5건 복구, 중복 효과, 분개 0건
- **시험 환경 보정:** 메일 연결 검사 비활성화, 입장 제한 dry-run, 운영 설정 변경 0건

`ATLAS_AUTH_1342_OBSERVE=1`은 두 루프백 JVM을 수집하는 Prometheus가 첫·마지막 표본을 확인할 때만 켠다. 수집 도구 없이 켜면 30초 후 검증이 실패한다. 실제 사업자 호출, A/B 분포, 혼합 버전, 장애 전체 반복과 자연 경과 기한 검증은 후속 범위다.

## RDD 기록

**이력서 한 줄 초안:** 중복 복귀로 승인 요청과 미확정 처리가 늘어나는 위험 → 두 프로세스에서 호출과 효과를 분리하고 고정 ID만 쓰는 방식과 비교 → 승인 직전부터 실행자 점유와 결과 대조를 적용하는 안 선택 → 정상 100건당 승인 요청 100회, 장애 후 중복 효과 0건 목표(로컬 통합 시험 추정, 미측정)

**1. 이유:** 동일한 요청 ID로 중복 효과가 막혀도 승인 호출을 줄일 가치가 있는가?

**2. 대안:** 조회 뒤에만 점유하거나 JVM 내부 락만 유지하면 어떤 순서에서 추가 호출이 남는가?

**3. 장애:** 승인은 끝났는데 응답이 끊기고 새 실행자가 기한을 넘겨 인수할 때 VOIDED로 닫아도 되는 근거는 무엇인가?
