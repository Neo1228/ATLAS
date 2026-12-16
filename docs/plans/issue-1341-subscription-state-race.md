# 구독 해지와 청구서 종결의 정합성

- 추적: [#1341](https://github.com/Neo1228/ATLAS/issues/1341), 2026-12-16
- 상태: △ Proposed, 격리 검증 완료
- 기준선: `main`의 `5d9d63ac27686c341274003c651ff2b2214ff9a0`

아래 경로와 행 번호는 설계 시점의 기준선이다. 시험 규모와 예산은 추정이며 관찰 결과는 [EXP-226](../03-experiments/EXP-226-subscription-state-race.md)에 따로 기록한다. 첫 반례는 `SubscriptionIntegrationTest`에서 분리한 순차 시험으로, 회차 A에서 두 번 실패하고 해지한 직후 세 번째 실패를 보낸다. 경합이 없어도 해지가 풀린다면 잠금뿐 아니라 상태 판정도 바꿔야 한다.

## 구현과 검증 이력

- 기준선 반례: `f1bc2de5`, 순차 시험과 합성 이력
- 제안 구현: [ADR-0205](../02-decisions/adr/ADR-0205-subscription-state-race.md), 구독 행 잠금과 결과 재생
- 호환성: `ATLAS_SUBSCRIPTION_STRICT_TRANSITIONS=false`, 기존 호출과 스케줄러 유지
- 격리 검증: 단위, 모듈 경계, PostgreSQL 경합과 HTTP 계약, V67 이력 보존
- Compose 진단: 새 DB에서 V75 적용, API 반영 4건 및 재생 3건 확인
- 통합 시 스키마 기대값: V75만 적용한 108개, #1340의 V73까지 포함하면 111개
- 미확정: 운영 정책 전환과 비교 부하의 지연 예산

## 문제와 성공 조건

가입자가 해지하거나 정지한 뒤 지난 청구 결과를 받으면 선택한 상태가 사라지거나, 미납 회차가 남았는데 다음 청구가 시작될 위험이 있다.

구매자는 다음 청구서가 발행되는지 알아야 하고, 운영자는 전달이 중복된 실패와 실제로 다시 실패한 시도를 구분해야 한다. 보호 단위는 구독 하나와 그 청구서 및 결과 기록이며, 실제 결제나 피해가 발생했다는 증거는 없다.

### 필수 불변식

- 해지 후 부활과 신규 발행 0건
- 일시정지의 임의 해제 0건
- 건너뛴 기간의 발행과 한 기간의 중복 발행 0건
- 같은 시도의 중복 집계와 다른 회차 연체의 오해소 0건
- 청구서 하나의 서로 다른 실패 세 번으로 `FAILED` 확정

최종 상태만 같아도 중간에 잘못 발행했거나 실패 응답만 늘렸다면 통과가 아니다. 각 커밋의 효과와 응답을 합법적인 순차 실행 중 하나로 설명해야 한다.

### 범위 밖(Non-goals)

- 자동 결제, 카드 보관, 외부 결제 호출과 수금
- 실패한 청구서의 임의 재개, 신규 상품 및 요금 정책
- 스케줄러 분리와 처리량 개선, 과거 해지 의도의 일괄 추정

## 기준선 사실과 확인 근거

### 기존 정책과 소유권

[D-235](../00-governance/decision-log.md) 및 [ADR-0136](../02-decisions/adr/ADR-0136-subscription-lifecycle-and-invoice-dunning.md) 18–37행은 주기와 단가 스냅샷, 기간별 발행, 실패하면 하루 뒤 재시도, 세 번째 실패와 성공 시 회복을 정한다. 해지와 복수 회차가 충돌할 때 우선순위는 미정이다.

[요구사항](../01-requirements/requirements-index.md)의 FR-018은 계정과 소유권 근거로만 쓴다. 구독 전용 FR이나 INV는 별도로 만든 적이 없다.

### 조회와 발행

[SubscriptionServiceImpl.java](../../Atlas-order/src/main/java/com/atlas/order/service/impl/SubscriptionServiceImpl.java) 119–248행에서 `pause`와 `skipNext`는 ACTIVE만, `resume`은 PAUSED만 허용한다. 이미 해지했다면 `cancel`은 해지 상태를 다시 돌려준다.

`generateDueInvoices`는 한 트랜잭션에서 1–100건을 조회하며, 중복 기간이 아니면 청구서를 만들고 회차를 전진시킨다. 반환값은 신규 행 수가 아니라 `due.size()`다.

[SubscriptionRepository.java](../../Atlas-order/src/main/java/com/atlas/order/repository/SubscriptionRepository.java)의 `findDueForBilling`은 `PESSIMISTIC_WRITE`와 `nextBillingAt <= now`를 쓰지만, 구매자 명령과 [청구서 저장소](../../Atlas-order/src/main/java/com/atlas/order/repository/SubscriptionInvoiceRepository.java)의 종결 조회는 잠금이 없다.

`requireOwnedSubscription`을 쓰는 읽기 전용 `listInvoices`에는 잠금을 추가하지 않는다.

### 누계와 시도 식별의 빈틈

[Subscription.java](../../Atlas-order/src/main/java/com/atlas/order/persistence/entity/Subscription.java) 95–148행과 [SubscriptionInvoice.java](../../Atlas-order/src/main/java/com/atlas/order/persistence/entity/SubscriptionInvoice.java) 79–95행의 규칙이 다르다. `recordFailure`는 회차별 횟수, `markPaymentFailed`는 해지나 정지와 관계없이 구독 누계로 연체를 판정하며 버전 열은 없다.

`markPaymentRecovered`는 누계를 0으로 만들고, `markPaid`는 재시도 시각만 지워 과거 실패 코드를 남긴다.

[V36](../../Atlas-application/src/main/resources/db/migration/V36__subscription_lifecycle.sql)의 `UNIQUE(subscription_id,period_start)`는 발행 중복만 방지한다.

[운영자 진입점](../../Atlas-application/src/main/java/com/atlas/application/controller/order/SubscriptionInvoiceOperatorController.java)의 `/paid`는 경로 ID, `/failed`는 추가로 `failureCode`를 받되 시도 식별자가 없다. 양쪽 모두 OPEN만 바꾸며 외부 호출은 없다.

### 기존 검증과 스케줄러

[기존 시험](../../Atlas-application/src/test/java/com/atlas/order/subscription/SubscriptionIntegrationTest.java) 53–93행은 같은 DECLINED 세 번과 생명주기를 따로 검증한다. `nextAttemptAt`은 기록값이며 종결 거절의 시간 조건이 아니다.

[설정](../../Atlas-application/src/main/resources/application.yml) 255–261행의 청구 기본값은 off, 최초와 반복 간격은 1분, 배치는 50건이다. 이미 [ADR-0196](../02-decisions/adr/ADR-0196-failure-propagation-isolation.md)과 [EXP-217](../03-experiments/EXP-217-failure-propagation-verification.md)에서 전용 스케줄러를 확인했다.

## 가정과 반증 계획

| 가정 | 근거 | 판정 기준 |
|---|---|---|
| A1 누계만으로도 상태 불일치 | A에서 2회, B에서 1회 실패하면 두 회차는 OPEN | T1과 T2에서 부모와 각 청구서를 SQL로 확인 |
| A2 순차 판정만 바꿔도 경합 잔존 | 상태 확인과 UPDATE 사이 다른 연결의 커밋 | T3–T5에서 실제 대기와 양방향 순차 결과 대조 |
| A3 실패 코드만으로 재전달 판별 불가 | 정상적인 다른 시도도 같은 실패 코드 | T6에서 같은 키 3건과 별개 키 3건 대조 |
| A4 부모 잠금의 대기 비용이 예산 이하 | 구독 단위로 규칙이 닫히지만 발행은 여러 구독 잠금 | T7–T10에서 독립 구독의 p95와 배치 순서 확인 |

A1이 이미 보존된다면 중복 수정은 추가하지 않는다. A2의 반증에는 두 트랜잭션의 실제 중첩이 필요하며, A3은 운영자가 같은 시도의 키를 재사용한다는 조건에서만 보장한다. A4가 기각되면 먼저 배치 크기와 잠금 순서의 영향을 분리한다.

## 제안하는 순차 모델

이 모델은 [ADR-0136](../02-decisions/adr/ADR-0136-subscription-lifecycle-and-invoice-dunning.md)의 후속 제안이다. 테스트 기준 모델은 서비스 메서드나 SQL을 복사하지 않는다.

| 항목 | 전이 규칙 |
|---|---|
| 청구서 `i`의 실패 | OPEN은 `attempt_count`, FAILED는 3, PAID 또는 VOID는 0 |
| 구독 표시 | 미해소값의 최댓값 `failedPaymentCount`, 없으면 0 |
| 잘못된 이력 | OPEN의 실패 3회 이상은 자동 정상화 대신 수동 조사 |
| 해지 또는 정지 | 지난 회차 결과 반영, 구매자 상태와 다음 발행 시각 유지 |
| ACTIVE와 PAST_DUE | 미해소 FAILED가 한 건이라도 있으면 PAST_DUE |
| 일시정지의 재개 | 미해소 FAILED가 있으면 409, 없으면 명시적 재개 |
| 실패 종결 | FAILED 재개방 금지, 다른 회차가 PAID여도 기존 연체 보존 |

일시정지는 구매자가 명시적으로 해지하거나 재개할 때만 바뀐다. 세 번째 실패보다 정지가 먼저 커밋됐다면 PAUSED를 유지하며, 실패가 먼저라면 PAST_DUE에서 정지를 409로 거절한다. 해지는 어느 쪽이 먼저든 CANCELLED로 끝난다.

같은 OPEN을 결제 성공과 세 번째 실패가 다투면 먼저 확정된 한쪽만 종결한다. 앞선 실패가 한 번이나 두 번인 경우에는 OPEN이므로 잇따른 성공도 합법이다. FAILED의 사후 해소는 별도 결정 전까지 수동 검토로 제한한다.

건너뛰기와 발행은 구매자가 본 회차 시작 시각을 기준으로 겨룬다. 발행이 선행하면 이전 회차를 건너뛰려는 요청은 409와 재조회 지시를 받고, 건너뛰기가 선행하면 해당 회차만 미발행이다. 이후 도래한 다른 회차의 발행은 별개다.

```mermaid
flowchart TD
    A["운영자: 청구서의 부모 ID만 조회"] --> B["구독 행 잠금"]
    C["구매자: 소유권 조건 / 발행: 도래 조건"] --> B
    B --> D{"운영자 종결인가?"}
    D -->|예| E["청구서 재조회와 잠금 후 요청 키 대조"]
    E -->|기존| F["같은 내용은 응답 재생, 다른 내용은 409"]
    E -->|신규| G["OPEN 확인, 시도 점유, 회차 갱신 후 flush"]
    G --> H["미해소 회차 재집계, 해지와 정지 우선"]
    D -->|아니오| I["상태와 기간을 다시 확인해 변경 또는 거절"]
    H --> J["한 트랜잭션 커밋, 실패 시 전체 롤백"]
    I --> J
```

## 대안과 비용

| 선택지 | 이점 | 판단 |
|---|---|---|
| 상태 조건만 변경, 기존 UNIQUE 유지 | 새 잠금이나 스키마 비용 0 | 중복 시도 미구분, A2 경합 잔존 |
| 버전 비교 후 재시도 | 경합이 드물면 대기 감소 | 부모 버전 강제 증가와 전체 재판정 비용 |
| 부모 잠금 후 자식 잠금과 결과 기록 | 처리 순서를 하나로 고정, 유실 응답 재생 | 결과별 행과 인덱스, 미해소 이력 조회 비용 |

회차가 달라도 재집계한 부모 값이 동일하면 버전 증가를 보장하지 않으므로, A4가 예산을 넘길 때에만 1회 버전 재시도를 대안으로 비교한다. 구독 단위 잠금과 결과 저장을 택하고 전역 락이나 별도 큐는 두지 않는다.

## 변경 파일과 구현 순서

| 약칭 | 경로 |
|---|---|
| `O` | `Atlas-order/src/main/java/com/atlas/order` |
| `A` | `Atlas-application/src/main/java/com/atlas/application` |
| `T` | `Atlas-application/src/test/java/com/atlas` |

### 1. 반례와 기준 모델

`T/order/subscription/SubscriptionIntegrationTest.java`의 기존 plan fixture를 참고하고 `T/order/subscription/SubscriptionRaceIntegrationTest.java`에서 커밋별 결과를 기준 모델과 대조한다. `T/support/SharedPostgresContainer.java`는 `postgres:18.6` 이미지와 클래스별 DB 구조를 유지한다. 운영 코드에 시험용 지연을 두지 않는다.

### 2. 쓰기 순서

`O/repository/SubscriptionRepository.java`에 소유권 조회와 ID 단독 쓰기 조회를 추가한다. `findDueForBilling`의 순서는 `nextBillingAt, subscriptionId`이며 대기에서 풀리면 ACTIVE와 기한 및 기간을 재확인한다.

`O/repository/SubscriptionInvoiceRepository.java`는 처음에 부모 UUID만 읽고 부모를 잠근 뒤 `invoiceId + subscriptionId`로 청구서를 다시 찾아 잠근다. 잠금 전에 청구서 엔티티를 영속성 컨텍스트에 올려 이전 상태를 재사용하지 않는다.

### 3. 상태 요약

`O/service/impl/SubscriptionServiceImpl.java`에 소유권 검사와 `markInvoicePaid`, `recordInvoiceFailure`의 공통 종결 경계를 둔다. `O/persistence/entity/SubscriptionInvoice.java`의 전이를 그대로 반영하고 flush한 뒤 같은 트랜잭션에서 미해소 최댓값과 FAILED 존재를 한 번 읽는다.

`O/persistence/entity/Subscription.java`의 누적과 초기화를 `applyDunningSummary(maxFailures, hasFailed, now)`로 대체한다. `resume`도 잠금 후 요약을 확인하며 갱신 실패를 삼키지 않는다.

### 4. 운영자 요청 계약

`A/controller/order/SubscriptionInvoiceOperatorController.java`에서 `POST /api/internal/payment/recovery/subscription-invoices/{invoiceId}/paid`와 `/failed`에 `Idempotency-Key`를 받고 `O/service/SubscriptionService.java`와 구현으로 `String idempotencyKey`를 전달한다. `A/dto/request/PaymentHttpRequest.java`의 `SubscriptionInvoiceFailure.failureCode`는 1–64자이며 공백뿐인 값은 거절한다.

| 구분 | 계약 |
|---|---|
| 유효한 키 | 1–128자, 공백과 제어 문자 거절, 잘라내기 금지 |
| 권장 값 | 개별 시도마다 UUID 하나 |
| 누락 또는 오류 | 400 |
| 존재하지 않는 청구서 | 404 |
| 상태와 내용의 충돌 | 409 |
| 같은 내용의 재생 | 최초 200 본문 |
| 인증 전 | 청구서와 결과 존재 정보 비노출 |

### 5. 저장 구조

`Atlas-application/src/main/resources/db/migration/V75__subscription_invoice_attempt.sql`에서 새 테이블 `subscription_invoice_attempt`를 만들되 V36은 바꾸지 않는다.

기간과 금액은 불변 청구서에서 읽고, PAID 응답에 이전 실패 코드가 남는 경우를 고려해 요청과 응답의 실패 코드 열을 나눈다.

| 대상 | 정의 |
|---|---|
| 식별자 | `invoice_id uuid` FK와 `request_key varchar(128)` 복합 PK |
| 결과 요청 | `action`은 PAID 또는 FAILED, `request_failure_code varchar(64)`는 FAILED만 필수 |
| 기록 시간 | `recorded_at timestamptz` |
| 응답 스냅샷 | `status_after, count_after, next_attempt_after, failure_code_after` |

### 6. 기존 키 우선

SQL과 저장값은 `O/repository/SubscriptionInvoiceAttemptRepository.java` 및 `O/persistence/projection/SubscriptionInvoiceAttemptRow.java`에 둔다. 부모와 청구서를 잠근 다음 OPEN 여부보다 기존 키를 먼저 확인한다. 같은 action과 trim한 코드면 첫 결과를 재생하고 다르면 409다.

신규 키는 OPEN일 때만 다음 전이를 계산해 `INSERT … ON CONFLICT DO NOTHING`으로 점유한다. 패자는 이미 기록된 값과 다시 비교하고, 승자는 전이와 부모 계산 및 응답을 한 트랜잭션에서 확정한다.

응답 시각은 마이크로초로 고정하며 새 테이블의 소유권은 기존 [소유권 선언](../../config/module-table-ownership.txt)의 `app order subscription_*`를 따른다. 중복 선언 대신 시험으로 확인하며 TTL 없이 결과를 보존하는 행당 비용을 측정한다.

### 7. 구매자 기간 검사

`A/controller/order/BuyerSubscriptionController.java`의 `POST /api/buyers/{buyerRef}/subscriptions/{subscriptionId}/skip`에 조회 응답의 `currentPeriodStart`를 `expectedPeriodStart`로 받는다. 값은 ISO-8601 Instant이며 소유권을 확인하고 잠근 뒤에 현재 기간과 비교한다.

매개변수나 형식이 잘못되면 400, 다른 기간이면 409와 재조회다. skip의 결과 재생은 보장하지 않고 pause/resume 응답이 유실되면 상태부터 다시 조회한다. GET과 `O/dto/response/SubscriptionResponse.java`의 반환 형식은 그대로 둔다.

### 8. 호환성 전환

두 필수 입력은 호환성이 바뀌므로 먼저 기존 서버에도 새 값을 전송하는 호출자 버전을 준비한다. 전체 쓰기 노드를 교체할 동안 구매자 변경, 운영자 종결, 발행을 함께 막고 진행 요청 종료와 상태 대조 뒤 재개한다. 이전 서버가 값을 무시하는 기간에는 새 계약을 보장하지 않는다. 전환 통제가 없으면 격리 검증까지만 진행한다.

## 검증 설계

### 합성 입력

기준 시각은 UTC `2026-01-01T00:00:00Z`, 단가는 39,000원, 수량은 2개, 주기는 30일로 가정한다. 회차 A는 1월 1일 이상 1월 31일 미만, 회차 B는 1월 31일 이상 3월 2일 미만이다. 테스트 전용 `Clock`으로 정확한 경계를 고정한다.

시나리오마다 별도 구독을 사용하고 모든 쓰기를 독립적으로 커밋한다. 운영자의 결과 등록 시각은 외부 수금 시각으로 해석하지 않는다.

| 시험 | 입력과 겹치는 순서 | 불변식 및 확인값 |
|---|---|---|
| T0 발행 경계 | A 종료 1µs 전, 정각, 이후 1µs. worker 2개와 서로 다른 실패 키 세 개 | 정각 전 0건, 이후 A 청구서 1건과 78,000원. 반환값과 INSERT 건수 구분 |
| T0 실패 경계 | 첫째와 둘째 실패 이후 세 번째 실패 | 첫 2회 재시도 시각은 등록 +1일, 세 번째는 FAILED와 PAST_DUE, 다음 시각 제거 |
| T1 해지 또는 정지 | A 2회 실패 이후 해지 또는 정지, 실패 한 건 추가, 다음 발행 실행 | A FAILED, 부모 상태와 다음 발행 시각 보존, 새 발행 0건, 정지 재개 409 |
| T2 여러 회차 | A 2회, B 1회 실패 뒤 A 세 번째 실패와 B 성공의 양방향 선행 | 2+1은 ACTIVE 및 2, 종결 후 A FAILED, B PAID, 구독 PAST_DUE와 3 |
| T2 부분 회복 | A 두 번 실패만 남은 시점에 B 성공 | 표시 2, 다른 회차 연체의 오해소 0건 |
| T3 명령 경합 | 해지 또는 정지와 A 세 번째 실패, 해지와 만기 발행을 양방향 실행 | 상태 우선순위, 발행이 선행하면 1건 보존, 해지 선행이면 0건 |
| T4 건너뛰기 | 정확한 기한에 A 시작값을 보낸 skip과 발행, 동일 skip 재전송 | skip 선행은 A 미발행 및 다음 3월 2일, 발행 선행은 1건 및 409 |
| T5 동시 종결 | A 두 번 실패 후 paid(K3)와 failed(K4)를 서로 다른 연결에서 요청 | 먼저 커밋한 한쪽만 200, 다른 쪽은 409, 미채택 키 0건 |
| T5 결과 비교 | PAID 선행과 FAILED 선행의 두 결과 | PAID이면 실패 이력 2, FAILED면 3 |
| T6 중복과 역순 | failed(K1) 응답 유실, K1 동시 재전달, K2 실패 뒤 K1 재생 또는 다른 내용 뒤 K3 실패 | K1 최초 본문 보존, 다른 내용과 paid(K1)는 409, 다른 키로 같은 실패 세 번 허용 |
| T7 롤백과 시간 초과 | 결과 삽입 뒤 예외, 별도 연결에서 부모 잠금, 해제 뒤 같은 키 | 중간 커밋 0건, SQLSTATE 55P03과 40P01 분리, HTTP 503과 Retry-After, 재시도 반영 1건 |
| T8 재기동 | 첫 컨텍스트가 커밋한 응답 폐기, 같은 DB의 두 번째 컨텍스트로 K1과 K2 요청 | K1 재생, K2만 증가, 구 버전의 쓰기 가능 구간 전환 보류 |
| T9 권한과 오류 | 미인증 운영자, 다른 buyer, 공백과 129자 키, 65자 실패 코드, 잘못된 기간 | 권한 거절과 입력 400 분리, 상태 및 기록 노출 0건, 유효한 별개 청구서의 같은 키 허용 |
| T10 규모와 정체 | 동시 도래 100개, 배치 1/50/100, 이력 1/100/1,000개, 가장 오래된 구독을 잠근 뒤 후속 요청 | 회차당 최대 1행, 시간 초과 배치의 부분 반영 0건, 다른 구독 대기와 배치 시간 분리 |

T0는 period, amount, `nextBillingAt`, `attempt_count`를 직접 확인한다. T1과 T2의 SQL 스냅샷은 부모 상태와 다음 발행 시각, 잘못된 연체 및 오해소 건수를 순차 기준과 대조한다. T3과 T4에서는 실제 대기 방향과 커밋 이력 및 2xx/409 수를 대조하며, skip 재전송으로 2개 기간을 넘긴 사례는 0건을 요구한다.

T5와 T6의 요청 대비 실제 결과 행 수와 응답 본문을 비교한다. T8은 최초 응답 스냅샷, 키 행과 버전별 쓰기를 확인한다. T9는 인증 거절과 부작용 0건을 확인하며 원문 비밀값을 기록하지 않는다. T10은 부모 취득 p95와 실제 대기 표본, 조회 계획 및 읽은 행, 처리 완료율을 구분한다.

### 실제 경합과 HTTP 계약

`TransactionTemplate`을 쓰는 독립 스레드 두 개가 서로 다른 `pg_backend_pid()`를 얻는다. 선행 요청은 서비스 반환 뒤 flush하고 커밋 직전 latch에서 기다린다. 별도 관찰 연결의 `pg_blocking_pids`와 SQL 종류로 대기를 확인한 다음 잠금을 해제한다.

선행을 바꾼 시험과 동시 출발 barrier를 각각 수행한다. 기다리지 않은 기준선 결과도 기록하지만 의도한 중첩이 생기지 않은 실행은 무효로 표시한다. 최대 대기 확인은 2초(추정)이며, finally에서 latch 해제와 executor 종료를 보장한다. `Thread.sleep`만으로 순서를 판정하지 않는다.

T7은 [예외 계약](../../Atlas-application/src/main/java/com/atlas/application/exception/GlobalExceptionHandler.java) 260–291행과 실제 503 및 `Retry-After`를 대조한다. 별도 연결이 부모를 잠근 동안 운영자가 POST하고 잠금을 풀어 같은 키로 다시 요청한다.

T9의 미인증 401과 인증된 잘못된 입력 400은 서로 다른 요청이다. [전용 인증 회귀 시험](../../Atlas-application/src/test/java/com/atlas/payment/PaymentRecoveryIntegrationTest.java) 119행을 참고해 `T/order/subscription/SubscriptionInvoiceHttpContractIntegrationTest.java`는 `@AutoConfigureMockMvc`와 실제 보안 필터를 사용한다. 구매자 경로는 실제 구매자 권한으로 검사한다.

### A/B 기준선과 표본

A는 호환 모드, B는 새 계약이며 같은 빌드와 마이그레이션을 사용한다. 기존 경로가 받지 않는 키나 예상 기간은 비교용 호출자에서만 제거한다. 데이터, 동기화 방식과 SQL 제한 시간은 동일하며, 기존 계약에 재생이 없던 사실도 결과에 남긴다.

| 조건 | 입력과 예산 |
|---|---|
| 재현 환경 | 추정 시드 1341, JDK 25, PostgreSQL 18.6, 단일 fork |
| 연결 | 앱 풀 10개, 획득 500ms, 관찰 연결 별도 |
| PostgreSQL 제한 | `SHOW lock_timeout` 5초, `SHOW statement_timeout` 30초, T7 지역 잠금만 200ms |
| 스케줄러 | 양쪽 off, `generateDueInvoices` 직접 실행 |
| 순서 반복(추정) | 준비 20회 제외, 순서별 100쌍과 5회 반복 |
| 부하 반복(추정) | 작업자 2/8개, 구독 1개 또는 100개, 준비 10초와 실행 60초, 역순 포함 5쌍 |
| 무결성 | 불변식 위반 1건 즉시 중단, 정상 2연결에서 5xx와 데드락 0건 |
| 지연 예산(추정) | 비경합 p95 증가 10ms 이하, 작업자 8개에서 부모 획득 p95 100ms 이하 |
| 완료율 예산(추정) | 정상 완료율 하락 1%p 이하, 5쌍의 중앙값과 최악값 동시 확인 |

`SharedPostgresContainer`는 앱 기본 JDBC URL이 아니므로 각 연결에서 제한 시간을 확인한다. T10은 컨테이너와 조회 조건을 초기화하고 같은 초기 행을 사용한다. 업무 시간은 고정 Clock, 지연은 `System.nanoTime()`으로 측정한다.

부모 조회 시간은 질의 비용을 포함한다. 별도 연결이 `pg_locks.waitstart`와 잠금 해제 시각을 5ms(추정)마다 표본화하며, 관찰하지 못한 대기는 0으로 채우지 않는다. p50/p95/p99, 표본 수와 결측 수, 충돌, 교착, 500/503, 커밋과 재생은 분모를 나눠 기록한다.

결과 행의 비용은 `pg_total_relation_size` 증가량을 새로 커밋된 키 수로 나눠 계산한다. 풀 획득의 500ms와 애플리케이션 지연 예산은 별개다. 반복별 방향이 엇갈리거나 GC, 외부 부하, 시드 차이로 오염된 경우에는 삭제 대신 원인과 재실행 결과를 함께 남긴다.

### 명령과 증거

아래 명령의 DB는 격리된 합성 시험 DB에 한정한다. 실제 계정이나 기존 DB를 연결하지 않고, 호스트 잠금과 guard를 확인한 다음에만 시작한다.

```sh
unset ATLAS_TEST_SHARD
export ATLAS_TEST_FORKS=1
git rev-parse HEAD
java -version
docker version
./gradlew :Atlas-order:classes :Atlas-application:bootJar
./gradlew :Atlas-application:test --rerun-tasks --tests 'com.atlas.order.subscription.SubscriptionIntegrationTest' --tests 'com.atlas.payment.PaymentRecoveryIntegrationTest.subscriptionInvoiceOperatorRouteRequiresDedicatedAuthentication'
./gradlew :Atlas-order:test --tests 'com.atlas.order.persistence.entity.SubscriptionDunningTest'
./gradlew :Atlas-application:test --rerun-tasks --tests 'com.atlas.order.subscription.*' --tests 'com.atlas.ModularDataOwnershipTest' --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.application.IdempotencyConformanceIntegrationTest'
python3 -B load-tests/subscription-state-race.py --profile smoke
./gradlew check
```

`SubscriptionRaceIntegrationTest` 장시간 조건은 `ATLAS_RACE_1341_OUT`을 설정한 실행기에서만 활성화한다. 실행별 `samples.csv`, `events.jsonl`, `plans.txt`, `manifest.json`에 실제 SHA와 변경 파일 해시 및 조건을 보관한다. HTTP만으로 커밋 직전의 두 스레드를 제어하기 어려워 k6 대신 서비스 경계를 시험한다.

`Atlas-order/src/test/java/com/atlas/order/persistence/entity/SubscriptionDunningTest.java`는 순수 모델과 여러 회차 우선순위를 확인한다. `T/application/IdempotencyConformanceIntegrationTest.java`에서 새 경로 두 개를 [ADR-0165](../02-decisions/adr/ADR-0165-idempotency-key-contract.md) 및 [EXP-185](../03-experiments/EXP-185-idempotency-contract-conformance.md)와 대조한다. 기존 순차 시험은 구분되는 세 키를 사용하고 시도 테이블을 먼저 정리한다.

### 읽기 전용 사전 대조

격리 사본에서 다음 집계를 실행한다. 사후에도 같은 스냅샷 조건과 분모로 비교하며, 누계 차이를 데이터 손상의 증거로 단정하지 않는다.

```sql
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
WITH d AS (
  SELECT s.subscription_id, s.status, s.failed_payment_count,
         COALESCE(MAX(CASE WHEN i.status = 'FAILED' THEN 3
                           WHEN i.status = 'OPEN' THEN i.attempt_count ELSE 0 END), 0) AS proposed,
         COALESCE(BOOL_OR(i.status = 'FAILED'), false) AS has_failed,
         COUNT(*) FILTER (WHERE i.status = 'OPEN' AND i.attempt_count >= 3) AS anomalous
    FROM subscription s LEFT JOIN subscription_invoice i USING (subscription_id)
   GROUP BY s.subscription_id, s.status, s.failed_payment_count
)
SELECT status, COUNT(*) AS subscriptions,
       COUNT(*) FILTER (WHERE failed_payment_count <> proposed) AS count_delta,
       COUNT(*) FILTER (WHERE (status = 'ACTIVE' AND has_failed)
           OR (status = 'PAST_DUE' AND NOT has_failed)) AS state_delta,
       SUM(anomalous) AS invalid_open
  FROM d GROUP BY status ORDER BY status;
COMMIT;
```

## 위험과 복구

### 데이터 해석의 한계

V36은 상태 전이 전체를 보존하지 않아 현재 집계만으로 과거 해지 의도를 복구하기 어렵다. 영향 구독만 빼고 발행하는 방법이 없으면 해당 운영 경로를 멈춘 뒤 수동 확인하며, 이전 K1을 새로운 키로 재등록하지 않는다.

### 시간 초과와 롤백

503은 `Retry-After` 이후 같은 키로 최대 2회(추정) 재시도하고 이후 조회한다. 409는 자동 재시도하지 않는다. 발행은 롤백을 확인한 다음 주기에 다시 판정하고, 데드락은 잠금 순서와 오래된 배치부터 찾는다. 기록과 결과 불일치가 확인되면 신규 쓰기를 중지한다.

- 차단: `ATLAS_SUBSCRIPTION_BILLING_ENABLED=false`, 구매자 변경과 운영자 종결 동시 통제
- 보존: 진행 트랜잭션 종료, 대조표와 미확정 요청 보관
- 복구: 호환 애플리케이션 복귀 후 읽기 검증, 종결 쓰기 차단 유지
- 금지: 새 테이블 삭제, 실제 수금과 상쇄 결제
- 주의: `ATLAS_PAYMENT_RECOVERY_OPERATOR_ENABLED`는 다른 경로까지 끄므로 일괄 적용 제외

### 관측과 중단 기준

- `atlas.subscription.transition{operation,outcome}`: 커밋 성공은 커밋 뒤 집계
- `atlas.subscription.parent.acquire`: 잠금 취득까지의 조회 포함 시간
- `atlas.subscription.dunning.mismatch`: 정상 전이와 어긋나는 이력
- 연결 기준: requestId, 역할, 변경 전후 상태와 대기 구간
- 비노출: 구매자, 요청 키와 실패 코드 원문
- 중단 기준: 불가능한 전이 1건, 또는 정상 부하에서 p95 예산 2회 연속 초과(추정) 후 원인 검토

### 의존성과 독립 측정

[#1334](https://github.com/Neo1228/ATLAS/issues/1334)와는 같은 청구 주기와 fixture를 쓰지만 스케줄러 풀 및 복구 지연은 #1334의 변수다. `SubscriptionServiceImpl` 또는 발행 fixture가 충돌하면 동작을 확인한 뒤 통합한다. 동시 적용한 빌드의 결과를 어느 한 변경에만 귀속하지 않는다.

[#1336](https://github.com/Neo1228/ATLAS/issues/1336)의 풀 실험과 이 부하는 동시에 실행하지 않는다. 선행 구현 의존성은 없다.

### 미결 정책

- 누계의 표기 의미 변경 또는 기존 필드와 별도 표시값 병행 여부
- FAILED 사후 납부와 정지 해제의 권한 및 증거
- 운영자의 안정적 키 보관과 skip 호출자의 예상 기간 전달

이 세 조건이 승인되기 전에는 읽기 대조와 격리 시험에 한정한다. 종결 상태 덮어쓰기나 중복 방지 계약의 운영 전환은 후속 결정이다.

### 완료 조건

- [ ] T0–T10 반례와 양방향 순서 및 커밋 효과 보관
- [ ] 권한, 재기동, 소유권, API 및 마이그레이션 확인
- [ ] 롤백 연습, 이력 보존과 키별 커밋 건수 대조
- [ ] 기간별 행 수, 지연 분포와 결측 비교
- [ ] [변경 증거 기준](../00-governance/change-evidence-standard.md)에 맞춘 EXP와 후속 ADR의 결과 기록
- [ ] [운영 가이드](../operations-guide.md)의 중단 기준과 [PR 서식](../../.github/PULL_REQUEST_TEMPLATE.md)의 검증 근거 일치

## RDD 기록

**이력서 한 줄 초안:** 지난 청구 결과가 해지 상태를 바꾸는 순차 반례 확인 → 누계와 회차별 집계 분리 및 버전 재시도 비교 → 구독 잠금과 시도별 응답 재생 → 합성 경합에서 해지 부활과 연체 오해소 및 중복 집계 각 0건 목표(전체 부하 미측정)

### 면접 질문 1

기간별 고유 제약이 있는데도 해지와 연체가 충돌하는 순차 반례는 무엇인가?

### 면접 질문 2

두 회차에서 응답이 역순으로 돌아오면 누계 합산, 최댓값, 버전 재시도가 각각 어떤 결과를 내는가?

### 면접 질문 3

커밋 뒤 최초 응답이 사라지고 다른 회차까지 종결됐다면 첫 요청을 어떻게 재생하는가?
