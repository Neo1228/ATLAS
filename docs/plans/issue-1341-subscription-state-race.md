# 구독 해지와 청구서 종결이 겹칠 때 연체 상태 정합성 보장

- Refs #1341 · [제안 원문](https://github.com/Neo1228/ATLAS/issues/1341) · 2026-12-16 · △ Proposed · 원본 계획과 구현 이력
- 기준선: `main`의 `5d9d63ac27686c341274003c651ff2b2214ff9a0`. 후속 작업은 이 worktree의 루트에서 시작한다. 새 결과가 생기기 전까지 아래 시험 규모·예산·목표·예시 값은 모두 **추정**이다. 코드 상수와 문서의 과거 측정은 별도로 표시했다.
- 첫 실행: `SubscriptionIntegrationTest`의 새 회귀 시험에서 **회차 A 실패 2회 → 해지 → A 실패 1회**를 순차 실행한다. 경합을 만들지 않아도 구독이 다시 연체로 바뀌는지 먼저 밝힌다. 이 반례는 잠금만으로 고칠 수 없다.

## 구현 진행 기록

- 기준선 분리: `f1bc2de5`에 순차 반례와 합성 이력 추가
- 반영 범위: [ADR-0205](../02-decisions/adr/ADR-0205-subscription-state-race.md)의 제안 경로, V75, 운영자 계약, 구매자 기간 검사, 잠금과 재생 시험
- 승인 전 제약: `ATLAS_SUBSCRIPTION_STRICT_TRANSITIONS=false` 유지, 기존 호출과 청구 스케줄러 보존
- 계획 대비 조정: A/B는 동일 빌드의 기존 경로와 새 경로를 교차 실행해 V75와 정렬 변경의 영향 분리
  - 원본 바이너리 대비 성능 주장은 제외
  - 실행 명령과 결과, 추가 검증은 [EXP-226](../03-experiments/EXP-226-subscription-state-race.md) 기준
- 이번 검증: 빌드와 Checkstyle, 설정·구독 단위 시험 및 아키텍처 검사 성공
  - 실제 호스트의 guard 종료 코드 6으로 PostgreSQL과 Docker 기동, 부하 시험 보류
  - #1340의 V73과 향후 통합 시 스키마 행 수 기대값 111, 본 브랜치에서는 108 유지
- 기존 분석 보존: 아래 경로와 행 번호, 후속 변경 대상은 최초 설계 시점 기준

## 목적과 성공 조건

**문제:** 가입자가 해지하거나 일시정지한 뒤 지난 청구 결과가 도착하면 선택한 상태가 사라지거나 미납 회차가 남았는데도 다음 청구가 시작될 수 있다.

구매자에게는 다음 발행 여부가, 운영자에게는 동일 시도와 새 실패의 구분이 중요하다. 실제 돈이 움직였거나 피해가 발생했다는 증거는 없다. 보호 단위는 구독 하나와 그 하위 청구서·결과 기록이다.

- 필수: 해지 후 부활·신규 발행, 일시정지 임의 해제, 건너뛴 기간 발행, 동일 기간 중복 발행, 동일 시도 중복 집계, 다른 회차 연체 오해소 **각 0건**. 적법한 서로 다른 실패 3회는 누락 없이 한 청구서에서 `FAILED`가 되어야 한다.
- 판정: 마지막 상태만 같아도 중간에 잘못 발행했다면 실패다. 각 커밋의 효과와 응답이 아래 순차 모델의 합법적인 순서 중 하나와 일치해야 한다. 오류만 늘려 경합을 피한 결과도 탈락이다.
- 범위 밖(Non-goals): 자동결제·카드 보관·외부 결제 호출·실제 수금, 실패한 청구서의 임의 재개, 신규 상품·요금 정책, 스케줄러 분리와 처리량 개선. 과거 해지 의도를 추측해 일괄 수정하지 않는다.

## 근거와 설계

### 사실(Fact)과 추적

| 위치 | 기준선에서 확인한 계약과 빈틈 |
|---|---|
| [D-235](../00-governance/decision-log.md), [ADR-0136](../02-decisions/adr/ADR-0136-subscription-lifecycle-and-invoice-dunning.md) 18–37행 | 1단계는 주기·단가 스냅샷, 기간별 발행, 실패 후 하루 뒤 재시도 시각, 3회 실패, 성공 시 회복이다. 해지와 여러 회차의 우선순위는 정하지 않았다. [요구사항](../01-requirements/requirements-index.md)의 FR-018은 계정·소유권 근거로만 인용한다. 구독 전용 FR/INV를 꾸며내지 않는다. |
| [SubscriptionServiceImpl.java](../../Atlas-order/src/main/java/com/atlas/order/service/impl/SubscriptionServiceImpl.java) 119–248행 | `pause`·`skipNext`는 ACTIVE, `resume`은 PAUSED만 허용한다. `cancel`은 재호출 시 현재 해지를 돌려준다. `generateDueInvoices`의 한 트랜잭션은 1–100개를 조회하고 기간별 미존재 시 생성 후 전진한다. 반환값은 새 행 수가 아니라 `due.size()`다. |
| [SubscriptionRepository.java](../../Atlas-order/src/main/java/com/atlas/order/repository/SubscriptionRepository.java), [SubscriptionInvoiceRepository.java](../../Atlas-order/src/main/java/com/atlas/order/repository/SubscriptionInvoiceRepository.java) | `findDueForBilling`만 `PESSIMISTIC_WRITE`와 `nextBillingAt <= now`를 쓴다. 구매자·종결은 일반 조회다. `requireOwnedSubscription`은 읽기 전용 `listInvoices`도 쓰므로 여기에 일괄 락을 붙이면 안 된다. |
| [Subscription.java](../../Atlas-order/src/main/java/com/atlas/order/persistence/entity/Subscription.java) 95–148행, [SubscriptionInvoice.java](../../Atlas-order/src/main/java/com/atlas/order/persistence/entity/SubscriptionInvoice.java) 79–95행 | `recordFailure`는 회차별 횟수, `markPaymentFailed`는 구독 누계로 판정한다. 누계가 임계 이상이면 해지·정지 여부 없이 연체로 쓴다. `markPaymentRecovered`는 누계를 0으로 만든다. `markPaid`는 재시도 시각을 지우지만 과거 실패 코드는 지우지 않는다. 상태에 버전 열이 없다. |
| [V36](../../Atlas-application/src/main/resources/db/migration/V36__subscription_lifecycle.sql), [운영자 진입점](../../Atlas-application/src/main/java/com/atlas/application/controller/order/SubscriptionInvoiceOperatorController.java) | `UNIQUE(subscription_id,period_start)`는 발행에만 적용된다. `/paid`는 경로 ID만, `/failed`는 추가로 `failureCode`만 받는다. 양쪽 모두 OPEN만 변경하고 시도 식별자가 없다. 실제 외부 호출은 없다. |
| [기존 시험](../../Atlas-application/src/test/java/com/atlas/order/subscription/SubscriptionIntegrationTest.java) 53–93행, [설정](../../Atlas-application/src/main/resources/application.yml) 255–261행 | 동일 DECLINED 세 번과 생명주기를 따로 검증한다. `nextAttemptAt`은 기록값이지 종결 요청을 거부하는 시각이 아니다. 청구 기본 off, 최초·반복 1분, 50건이다. [ADR-0196](../02-decisions/adr/ADR-0196-failure-propagation-isolation.md)과 [EXP-217](../03-experiments/EXP-217-failure-propagation-verification.md) 기준 이미 전용 스케줄러다. |

### 가정(Assumption)과 반증

| 가정 | 관찰 근거 | 검증·기각 조건 |
|---|---|---|
| A1. 누계만으로도 상태가 어긋난다. | 회차 A 2회, B 1회 실패면 각 회차는 OPEN인데 누계는 3이다. | 순차 시험 T1·T2에서 SQL로 두 자식과 부모를 확인한다. 이미 보존된다면 중복된 상태 변경은 추가하지 않는다. |
| A2. 동시 갱신은 순차 규칙 수정만으로 막히지 않는다. | 상태 확인과 UPDATE 사이에 다른 연결의 커밋이 가능하다. | T3–T5에서 두 연결이 실제 겹친 흔적과 직렬 순서별 대조를 남긴다. 겹치지 않은 실행은 반증이 아니다. |
| A3. 같은 실패 코드만으로 재전달을 알 수 없다. | 기존 시험의 정상 시도 세 건도 같은 코드다. | T6에서 같은 요청 키 3회와 별개 키 3회를 비교한다. 호출자가 안정적인 키를 재사용하지 못하면 자동 구분을 출시하지 않는다. |
| A4. 부모 한 행 직렬화가 감당 가능한 비용이다. | 같은 구독 안에만 규칙이 닫히지만 발행 배치는 여러 부모를 잠근다. | T7–T10에서 다른 구독의 p95까지 악화되면 배치 크기·잠금 순서를 먼저 격리해 측정한다. |

### 제안하는 순차 기준 모델

아래는 모두 **△ Proposed**다. 구현 전에 [ADR-0136](../02-decisions/adr/ADR-0136-subscription-lifecycle-and-invoice-dunning.md)에 정정이 아닌 후속 결정으로 연결한다. 테스트용 순수 모델은 서비스 메서드·SQL을 재사용하지 않는다.

1. 청구서 `i`의 미해소 횟수는 OPEN이면 `attempt_count`, FAILED면 3, PAID·VOID면 0이다. 구독의 표시값 `failedPaymentCount`는 합이 아니라 이들의 **최댓값**(없으면 0)으로 제안한다. 과거 누계 의미가 바뀌므로 승인 전에는 그림자 대조만 한다. 3 이상인 OPEN 등 잘못된 기존 상태는 정상화하지 않고 검토 대상으로 분리한다.
2. 해지(CANCELLED)는 불변이다. 정지(PAUSED)는 명시적 재개·해지만 바꾼다. 이 둘에서도 과거 OPEN의 결과는 반영하되 기간·다음 발행 시각을 바꾸지 않는다. 그 외에는 미해소 FAILED가 하나라도 있으면 PAST_DUE, 아니면 ACTIVE다. 해지·정지 중에도 표시값과 원본 청구서는 보존한다.
3. FAILED는 기존 OPEN 전용 규칙을 유지해 종결된 상태로 둔다. 다른 회차의 성공은 해결책이 아니다. 미해소 FAILED가 있는 정지에서 재개는 409로 보류한다. 운영자가 FAILED를 사후 해소하는 절차는 별도 정책 결정 전까지 수동 검토만 가능하다. 단독 PAID 성공으로 모든 연체가 해결된다고 약속하지 않는다.
4. 세 번째 실패와 정지가 경합하면 정지 선행 시 PAUSED 유지, 실패 선행이면 PAST_DUE에서 정지 요청이 409다. **성공 응답이 난** 정지 의사만 보존한다. 해지는 어느 쪽이 먼저든 최종 CANCELLED다. 성공·실패가 같은 OPEN을 다투면 먼저 종결한 한쪽만 성공한다. 단, 1·2회 실패는 종결이 아니므로 뒤의 성공은 합법이다.
5. 발행과 건너뛰기는 사용자가 본 회차 시작 시각으로 식별한다. 먼저 발행했다면 이미 끝난 회차의 건너뛰기는 409로 재조회시키고, 새 회차까지 자동으로 넘기지 않는다. 먼저 건너뛰면 해당 기간 발행은 없다. 누적 기한이 지났다면 후속 기간 발행은 별도 허용한다.

```mermaid
flowchart TD
    A["운영자: 청구서의 부모 ID만 조회"] --> B["구독 행 잠금"]
    C["구매자: 소유권 조건 / 발행: 도래 조건"] --> B
    B --> D{"운영자 종결인가?"}
    D -->|예| E["청구서 재조회·잠금 후 요청 키 대조"]
    E -->|기존| F["같은 사실은 기존 응답, 다른 사실은 409"]
    E -->|신규| G["OPEN 확인 → 시도 점유 → 회차 갱신·flush"]
    G --> H["미해소 회차 재집계 및 해지·정지 우선"]
    D -->|아니오| I["상태와 대상 기간 재확인 후 변경 또는 거절"]
    H --> J["한 트랜잭션 커밋, 실패 시 모두 롤백"]
    I --> J
```

### 대안과 복잡도 비용

| 선택지 | 이점 | 채택·기각 기준 |
|---|---|---|
| 상태 조건만 고치고 기존 UNIQUE 유지 | 새 잠금·스키마 비용이 없다. | A1만 해결한다. 같은 실패 코드의 재전달과 새 시도가 구분되지 않고 A2에 취약하다. 단독 기각. |
| 구독과 청구서의 버전 비교 후 재시도 | 경합이 드문 독립 쓰기에서 대기 감소 가능. | 두 부모 결과 재계산이 같은 값으로 끝나면 부모 버전이 늘지 않을 수 있다. 강제 증가·전체 재시작·재판정이 필요하다. A4가 깨질 때만 1회 재시도 후보로 비교한다. |
| **부모 → 자식 잠금 + 결과 키 기록** | 한 구독의 모든 변경을 한 순서로 설명하고 커밋 응답 유실도 복구한다. | 짧은 대기, 결과별 행 1개 및 인덱스, 미해소 이력 조회 비용을 감수한다. 전역 락·별도 큐는 도입하지 않는다. |

## 변경 범위와 구현 순서

아래 파일은 **후속 변경 대상**이다. 신규 파일은 경로와 책임을 제안한 것이며 현재 존재하는 것으로 간주하지 않는다. `O` = `Atlas-order/src/main/java/com/atlas/order`, `A` = `Atlas-application/src/main/java/com/atlas/application`, `T` = `Atlas-application/src/test/java/com/atlas`.

1. **관찰 우선**: `T/order/subscription/SubscriptionIntegrationTest.java`의 기존 plan fixture를 재사용한다. `T/order/subscription/SubscriptionRaceIntegrationTest.java`(신규)에서 기준선 증상을 기록하고 커밋별 대조 모델을 둔다. `T/support/SharedPostgresContainer.java`는 기존 `postgres:18.6`과 클래스별 DB 생성을 유지한다. 운영 경로에 테스트용 sleep을 추가하지 않는다.
2. **명령 순서**: `O/repository/SubscriptionRepository.java`에 소유자 조건부·ID 단독 쓰기 전용 조회를 추가한다. `findDueForBilling` 정렬은 `nextBillingAt, subscriptionId`로 고정하고 대기 후 ACTIVE·기한·기간을 다시 본다. `O/repository/SubscriptionInvoiceRepository.java`는 ID로 부모 UUID만 조회한 뒤 부모를 잠그고 `invoiceId + subscriptionId`로 청구서 쓰기 잠금을 얻는다. 첫 조회 때 엔티티를 영속성 컨텍스트에 올려 낡은 상태를 재사용하지 않는다. 종료 경로가 자식부터 쓰지 않게 한다.
3. **상태 계산**: `O/service/impl/SubscriptionServiceImpl.java`에 쓰기용 소유권 검사와 `markInvoicePaid`·`recordInvoiceFailure` 공통 종결 경계를 둔다. `O/persistence/entity/SubscriptionInvoice.java`의 기존 회차 전이를 보존하고 명시적으로 flush한 뒤 같은 트랜잭션에서 미해소 최대값과 FAILED 존재를 한 번 조회한다. `O/persistence/entity/Subscription.java`의 단순 누적·초기화를 `applyDunningSummary(maxFailures, hasFailed, now)`로 교체한다. `resume`도 잠금 뒤 요약을 확인한다. 갱신 실패 시 예외를 삼키지 않는다.
4. **재전송 계약**: `A/controller/order/SubscriptionInvoiceOperatorController.java`의 `POST /api/internal/payment/recovery/subscription-invoices/{invoiceId}/paid` 및 `/failed`에 `Idempotency-Key`를 필수로 제안한다. `O/service/SubscriptionService.java`와 구현에 `String idempotencyKey`를 더한다. `A/dto/request/PaymentHttpRequest.java`의 `SubscriptionInvoiceFailure.failureCode`(1–64자, 공백 거절)는 유지한다. UUID 키를 권고하되 허용 길이는 1–128, 공백·제어 문자를 거절하고 자르지 않는다. 키 누락·오류는 400, 없는 청구서는 404, 상태·사실 충돌은 409, 재생은 최초 200 본문이다. 인증 전에는 결과 존재 여부를 노출하지 않는다.
5. **결과 저장**: `Atlas-application/src/main/resources/db/migration/V<next>__subscription_invoice_attempt.sql`(신규, 통합 직전 빈 번호 배정, V36 변경 금지)에 `subscription_invoice_attempt`를 추가한다. `invoice_id uuid` FK, `request_key varchar(128)` 복합 PK, `action`(PAID/FAILED), `request_failure_code varchar(64)`(FAILED만 필수), `recorded_at timestamptz`, 응답용 `status_after, count_after, next_attempt_after, failure_code_after`를 둔다. 원래 기간·금액은 불변 청구서에서 읽는다. 요청의 코드와 응답의 최종 실패 코드는 구분한다. PAID 뒤에도 이전 실패 코드가 있을 수 있기 때문이다.
6. **재생 순서**: `O/repository/SubscriptionInvoiceAttemptRepository.java`, `O/persistence/projection/SubscriptionInvoiceAttemptRow.java`(신규)에만 SQL과 저장값을 둔다. 부모·자식 잠금 뒤 **OPEN 검사 전에** 기존 키를 대조한다. 같은 action·trim한 코드면 최초 결과를 돌려주고 다른 내용은 409다. 신규라면 OPEN 검사 뒤 전이 예정값을 계산하고 `INSERT … ON CONFLICT DO NOTHING`으로 먼저 점유한다. 패자는 기존 값을 재판정하고, 승자는 전이·요약·응답을 같은 트랜잭션으로 확정한다. 시간은 저장 정밀도(마이크로초)로 맞춰 최초 응답과 재생이 일치하게 한다. [소유권](../../config/module-table-ownership.txt)의 `app order subscription_*`에 이미 포함되므로 중복 규칙 대신 테스트로 확인한다. TTL 없이 보존하되 행당 비용은 측정한다.
7. **건너뛰기**: `A/controller/order/BuyerSubscriptionController.java`의 `POST /api/buyers/{buyerRef}/subscriptions/{subscriptionId}/skip`에 `expectedPeriodStart`(ISO-8601 Instant, 조회 응답의 `currentPeriodStart`)를 필수 요청 파라미터로 제안한다. 서비스에도 전달해 소유권·잠금 후 현재 기간과 비교한다. 누락·형식 오류 400, 불일치 409 후 재조회다. skip에는 결과 재생을 약속하지 않는다. pause/resume은 이전 명령의 무조건 재전송을 금지하고 응답 유실 시 먼저 재조회한다. GET과 `O/dto/response/SubscriptionResponse.java`의 필드 형식은 바꾸지 않는다.
8. **승인과 배포**: 두 필수 입력은 호환성 변경이다. 먼저 기존 서버에 새 값을 전송하는 호출자 버전을 준비하고, 모든 쓰기 노드를 교체하는 동안 구매자 변경·운영자 종결·발행을 멈춘다. 이전 요청이 완료되고 기록 대조가 끝난 뒤 새 계약을 함께 연다. 이전 서버의 무시 구간은 보장 대상이 아니다. 전환 통제가 불가능하면 설계와 재현 시험까지만 진행한다.

## 검증 설계

### 시험 입력과 관찰표

합성 기준값(추정): UTC `2026-01-01T00:00:00Z`에 단가 39,000원, 수량 2, 30일 주기로 시작한다. A는 1월 1일 이상 1월 31일 미만, B는 1월 31일 이상 3월 2일 미만이다. 테스트 전용 `Clock`을 주입해 1월 31일·3월 2일의 정확한 경계에서 발행한다. 각 행에는 새 구독을 쓰고 모든 쓰기는 별도로 커밋한다. 운영자의 수동 결과 등록 시각은 외부 수금 시각이 아니다.

| ID | 입력 → 순서 | 기대 결과와 불변식 | 관찰 |
|---|---|---|---|
| T0 정상·시각 경계 | A 종료 1µs 전, 정각, 1µs 후에 발행 실행 → 중복 worker 2개 → 서로 다른 키로 3회 실패 | 정각 전 0, 정각부터 A 1건·78,000원. 실패 1·2회는 기록 시각 +1일, 세 번째는 FAILED·재시도 시각 없음·PAST_DUE | 기간·금액·nextBillingAt·attempt_count, worker 반환값과 INSERT 수 각각 집계 |
| T1 순차 해지·정지 | A 2회 실패 → 해지 또는 정지 → 세 번째 실패 → 다음 발행 실행 | A FAILED, 부모 CANCELLED 또는 PAUSED 보존, 예상 발행 0. 정지 후 재개는 미결 연체 시 409 | 전이 전후 부모 상태·다음 시각·발행 수 |
| T2 복수 회차 | A·B OPEN → A 2회, B 1회 실패 → A 3차 실패 → B 성공. B 성공과 A 3차 순서도 교환 | 2+1 시점 ACTIVE·표시 2, 종결 후 A FAILED·B PAID·부모 PAST_DUE·표시 3. A 2회만 실패한 뒤 B 성공이면 표시 2 | 잘못된 연체·오해소 수와 순차 대조표 |
| T3 두 명령 경합 | 해지·정지와 A 3차 실패의 양쪽 선행 순서 강제. 해지와 만기 발행도 교환 | 상태 우선순위 준수. 발행 선행 시 그 1건은 이력 보존, 해지 선행 시 새 발행 0 | 실제 대기 방향, 커밋 이력, 2xx·409 수 |
| T4 건너뛰기 | 정각에 A 시작 시각을 담은 skip과 발행 경합 → 같은 skip 재전송 | skip 선행 시 A 미발행·다음 3월 2일, 발행 선행 시 A 1건·skip 409. 재전송으로 두 기간 전진 0 | 기간 집합과 다음 시각, stale 409 |
| T5 동시 종결 | A 실패 2회 상태에서 paid(K3)와 failed(K4)를 두 연결로 전송 | 먼저 커밋한 한 건만 200, 다른 건 409. 성공 선행은 PAID·실패 이력 2, 실패 선행은 FAILED·3 | 응답과 커밋된 시도 수, 미채택 키 잔존 0 |
| T6 중복·역순 | failed(K1) 응답 유실 → K1 동시 재전달 → K2 실패 → K1 재생·다른 코드·paid(K1) → K3 실패 | 재생은 최초 1회 응답, 저장 횟수는 되감지 않는다. 다른 사실은 409. 동일 코드의 별도 키로는 실패 3회 가능 | 요청 수 대비 실제 결과 행 수, 재생 본문 비교 |
| T7 부분 실패·타임아웃 | 결과 행 삽입 뒤 예외로 전체 롤백, 별도 연결의 부모 잠금으로 lock_timeout 유도 → 해제 후 같은 키 재시도 | 중간 변경 0건. [예외 계약](../../Atlas-application/src/main/java/com/atlas/application/exception/GlobalExceptionHandler.java) 260–291행의 503·Retry-After 확인. 새 트랜잭션에서 1회만 반영 | SQLSTATE 55P03·40P01, 롤백·503·재시도 수 |
| T8 재기동·교체 | 동일 DB의 첫 컨텍스트 종료 전 커밋 후 응답 폐기 → 두 번째 컨텍스트에서 K1 재생. 교체 전 쓰기 잠금 확인 | K1 재생, 후속 실패는 K2로만 증가. 구 버전이 쓰기 가능한 혼합 구간이면 전환 보류 | 최초 응답 스냅샷·키 행·버전별 쓰기 수 |
| T9 권한·입력 | 미인증 운영자, 다른 buyer, 공백·129자 키, 65자 실패 코드, 잘못된 기간, 유효한 별개 청구서에서 같은 키 | 기존 보호 계층의 거부 응답, 입력은 400. 상태·기록 노출 0. 별개 청구서는 독립 | 인증 경로·거절 코드와 효과 0건, 원문 비밀값 기록 금지 |
| T10 규모·정체 | 동일 시각 도래 100개, 배치 1/50/100, 단일 구독 이력 1/100/1,000개, 가장 오래된 한 부모 잠금 후 나머지 요청 | 회차당 최대 1행, 시간 초과 배치는 부분 커밋 없이 재실행. 다른 구독 대기 증폭을 별도 집계 | 배치 전체 시간, 부모 취득 p95, 실제 대기 표본, 조회 계획·읽은 행·처리 완료율 |

동시 시험은 `TransactionTemplate`을 쓰는 독립 스레드 두 개에서 `pg_backend_pid()`가 다른지 확인한다. 먼저 들어간 트랜잭션은 서비스 반환 후 flush하고 커밋 직전 latch로 정지한다. 별도 관찰 연결로 `pg_blocking_pids`와 SQL 종류를 확인한 뒤 해제한다. 기준선에서 상대가 대기 없이 끝나는 경우도 결과로 남긴다. 역순·동시 출발 barrier도 각각 수행한다. 대기 확인은 최대 2초(추정), finally에서 latch 해제와 executor 종료를 보장한다. 기준선에서 의도한 중첩에 실패하면 무효로 표시한다. `Thread.sleep`만으로 선후를 단정하지 않는다.

**T7·T9의 HTTP 계약은 별도 시험이다.** 신규 `T/order/subscription/SubscriptionInvoiceHttpContractIntegrationTest.java`는 [전용 인증 회귀 시험](../../Atlas-application/src/test/java/com/atlas/payment/PaymentRecoveryIntegrationTest.java) 119행처럼 운영자 인증을 켠 격리 컨텍스트에서 `@AutoConfigureMockMvc`와 실제 보안 필터를 쓴다. T7의 서비스 시험은 SQLSTATE와 롤백을 검증한다. HTTP 시험은 다른 연결이 부모를 잠근 채 유효한 운영자·입력으로 POST하고 503과 `Retry-After`를 확인한다. 잠금을 해제한 뒤 같은 키로 재전송해 200과 1회 반영을 확인한다. T9는 미인증 401과 인증된 잘못된 입력 400을 다른 요청으로 검증한다. 구매자 경로는 해당 구매자 권한으로 검사한다. 서비스 직접 호출로 HTTP 상태나 헤더를 추론하지 않는다.

### 기준선(Baseline)·측정·기각 조건

- A는 현재 코드에 관찰 시험만 추가, B는 제안 적용. 같은 입력을 받는 외부 어댑터에서만 A의 없는 키·기대 기간을 제거한다. A에서 재생 계약이 없었다는 사실 자체를 기록한다. A와 B의 시험 데이터·동기화 방식·SQL 타임아웃을 동일하게 고정하며 별도의 요구사항 변경과 섞지 않는다.
- **추정 실험 설계:** 시드 1341, JDK 25, PostgreSQL 18.6, 단일 fork, 동일 호스트·컨테이너 제한. `SharedPostgresContainer`의 URL은 기본 앱 URL이 아니므로 모든 시험 연결에서 `SHOW lock_timeout`, `SHOW statement_timeout`을 확인하고 각각 5초·30초로 맞춘다. T7만 200ms의 지역 잠금 한도로 축소한다. 앱 풀 10, 획득 500ms, 관찰 연결 별도. 스케줄러는 양쪽 off로 고정하고 `generateDueInvoices`를 직접 구동한다.
- **추정 반복:** 시나리오별 20회 웜업 제외, 순서별 100쌍 × 5회. 부하 시험은 동시 실행 2/8개, 한 구독 집중과 100개 분산을 나누고 10초 웜업 후 60초씩 A/B, B/A 교대 5쌍. 동일 초기 행과 커밋 순서별 결과를 CSV로 남긴다. T10은 컨테이너·쿼리 상태를 초기화해 조건별 비교한다. 고정 시계는 업무용이며 지연은 `System.nanoTime()`으로 잰다.
- 부모 조회 시작→획득은 질의 시간 포함이다. 순수 잠금 대기는 별도 관찰 연결에서 `pg_locks.waitstart`와 잠금 해제 시각을 5ms 간격(추정)으로 표본화한다. 놓친 대기는 0으로 채우지 않는다. p50/p95/p99, 표본 수·결측 수, 충돌·교착·500·503·커밋·재생의 분모를 분리한다. 결과 행의 실제 단가는 `pg_total_relation_size`의 증가량을 커밋된 새 키 수로 나눈다.
- **판정(추정):** 필수 불변식 위반 1건이면 중단한다. 정상 2연결 조건에서 5xx·데드락 0, 비경합 p95 증가 10ms 이하, 8개 경합에서 부모 획득 p95 100ms 이하와 정상 완료율 하락 1%p 이하를 임시 예산으로 둔다. 500ms 풀 획득 시간과 달리 이 값은 애플리케이션 실험 예산이다. 5쌍의 중앙값과 최악값을 함께 보고하고 결과가 엇갈리면 보류한다. GC·외부 부하·시드 불일치·시험 오염은 삭제하지 말고 원인과 재실행을 병기한다.

### 실행 명령과 증거

기존 명령은 지금 존재하는 클래스에 한정한다. JDK 25와 Docker 사용, 실제 계정·기존 DB·개인 환경 변수 주입 금지. 아래는 후속 작업자가 실행할 명령이지 이번 단계의 통과 기록이 아니다.

```sh
unset ATLAS_TEST_SHARD
export ATLAS_TEST_FORKS=1
git rev-parse HEAD
java -version
docker version
./gradlew :Atlas-order:classes :Atlas-application:bootJar
./gradlew :Atlas-application:test --rerun-tasks --tests 'com.atlas.order.subscription.SubscriptionIntegrationTest' --tests 'com.atlas.payment.PaymentRecoveryIntegrationTest.subscriptionInvoiceOperatorRouteRequiresDedicatedAuthentication'
```

**신규 시험 구현 후** 각 단계에서 사용한다. `SubscriptionRaceIntegrationTest`는 `ATLAS_RACE_1341_OUT` 지정 시에만 장시간 조건을 실행하고 매회 `samples.csv`, `events.jsonl`, `plans.txt`, `manifest.json`을 새 하위 폴더에 쓴다. A·B는 별도 빌드로 동일 명령을 실행하고, 산출물에 실제 SHA와 변경 파일 해시를 넣는다. k6 대신 서비스 경계 시험을 쓴다. HTTP 요청만으로 커밋 직전 순서와 스레드별 트랜잭션을 강제할 수 없기 때문이다.

```sh
./gradlew :Atlas-order:test --tests 'com.atlas.order.persistence.entity.SubscriptionDunningTest'
./gradlew :Atlas-application:test --rerun-tasks --tests 'com.atlas.order.subscription.*' --tests 'com.atlas.ModularDataOwnershipTest' --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.application.IdempotencyConformanceIntegrationTest'
out="$PWD/.local/out/issue-1341/$(git rev-parse --short HEAD)-$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$out"
ATLAS_RACE_1341_OUT="$out" ./gradlew :Atlas-application:test --rerun-tasks --tests 'com.atlas.order.subscription.SubscriptionRaceIntegrationTest'
./gradlew check
```

- 신규 `Atlas-order/src/test/java/com/atlas/order/persistence/entity/SubscriptionDunningTest.java`는 해지·정지 우선순위와 복수 회차의 순수 모델 비교, `T/application/IdempotencyConformanceIntegrationTest.java`는 새 두 경로의 [ADR-0165](../02-decisions/adr/ADR-0165-idempotency-key-contract.md) 및 [EXP-185](../03-experiments/EXP-185-idempotency-contract-conformance.md) 계약을 담당한다. 기존 순차 시험은 구분 가능한 세 키와 시도 테이블 우선 정리로 갱신한다.
- **읽기 전용 사전 대조**: 격리된 사본에서 다음 집계를 실행한다. 사후에는 같은 스냅샷 조건과 분모로 다시 비교한다. 누계 불일치는 새 정의와의 차이지 곧바로 데이터 손상의 증거는 아니다.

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

## 위험·복구와 완료 기준

- **난이도 상:** 가장 큰 위험은 과거 데이터의 의사 복원이 불가능하다는 점이다. 과거 상태 전이 전체가 V36에 없으므로 집계만으로 원래 해지 여부를 판정하지 않는다. 영향을 받는 구독은 발행에서 제외할 방법이 없으면 발행 자체를 중지하고 수동 검토한다. 이전 K1을 새 키로 재등록하지 않는다.
- **장애 대응:** 503은 Retry-After 이후 같은 키로 최대 2회(추정)만 재시도하고 이후 조회·검토한다. 409는 자동 재시도하지 않는다. 발행은 롤백을 확인한 뒤 다음 주기에 다시 판정하며, 데드락은 잠금 순서와 오래된 batch를 먼저 찾는다. 기록·결과 불일치가 있으면 신규 쓰기를 멈춘다.
- **관찰 제안:** `atlas.subscription.transition{operation,outcome}`, `atlas.subscription.parent.acquire`, `atlas.subscription.dunning.mismatch`를 저카디널리티로 수집한다. 커밋 성공은 커밋 뒤만 계수한다. 로그·트레이스는 requestId, 역할, 상태 전후와 대기 구간만 연결한다. 구매자·요청 키·실패 코드 원문을 라벨이나 원자료에 넣지 않는다. 불가능한 전이 1건이면 즉시 정지, 정상 부하 p95 예산 2회 연속 초과(추정)면 원인 검토다.
- **롤백:** 청구 플래그 `ATLAS_SUBSCRIPTION_BILLING_ENABLED=false`를 적용하고 구매자 변경과 종결 경로를 통제한다. `ATLAS_PAYMENT_RECOVERY_OPERATOR_ENABLED`는 다른 운영자 경로도 제어하므로 일괄로 끄지 않는다. 트랜잭션 종료 → 대조표와 미확정 요청 보전 → 호환 애플리케이션으로 복귀 → 읽기 검증 순이다. 새 테이블을 삭제하지 말고, 이전 버전이 키를 무시하면 종결 쓰기는 차단한 채 재배포한다. 실제 수금·상쇄 결제를 하지 않는다.
- **의존성:** [#1334](https://github.com/Neo1228/ATLAS/issues/1334)와 동일 주기·시험 데이터만 공유한다. 스케줄러 풀·복구 지연은 #1334의 변수다. 두 변경이 함께 들어간 빌드의 개선을 한쪽에 귀속하지 않는다. `SubscriptionServiceImpl`·발행 fixture 충돌은 기존 동작 대조 후 병합한다. [#1336](https://github.com/Neo1228/ATLAS/issues/1336)의 풀 실험과 동시에 실행하지 않는다. 선행 구현 의존성은 없다.

### 미결(Open question)

1. 누계의 외부 의미를 최댓값으로 바꿔도 되는가? 아니면 기존 응답 필드와 별도 미해소 횟수를 병행할 것인가? 승인 전에는 읽기 대조와 회귀 시험까지만 진행한다.
2. FAILED 사후 납부와 정지 해제의 권한·증거는 무엇인가? 결정 전에는 종결 상태를 덮지 않는다.
3. 운영자가 동일 실제 시도에 동일 키를 보관할 수 있고 skip 호출자가 조회한 기간을 보낼 수 있는가? 불가능하면 중복 방지 보장을 발표하지 않는다.

### 완료 조건 체크리스트

- [ ] T0–T10의 기준선 반례·반증과 각 커밋의 허용 순서를 보관하고, 정책 미결을 채택·기각으로 구분했다.
- [ ] 정상·권한·실패·재시작 시험과 소유권·API·마이그레이션 검증, 롤백 연습을 완료했다.
- [ ] 기존 이력 보존, 키별 커밋 수, 기간별 행 수, 거래 지연 분포와 표본 손실을 전후 대조했다.
- [ ] [변경 증거 기준](../00-governance/change-evidence-standard.md)에 맞춰 `docs/03-experiments/EXP-<미배정>-subscription-state-race.md`, 후속 ADR, [운영 가이드](../operations-guide.md)에 결과·반례·중단 조건을 남겼다. 번호는 통합 직전 배정한다. [PR 서식](../../.github/PULL_REQUEST_TEMPLATE.md)의 검증·위험·추적에 같은 결과를 쓴다.

## RDD 기록

**이력서 한 줄 초안:** 해지 뒤 과거 청구 결과가 가입 상태를 바꾸는 위험 → 누계와 회차별 결과를 분리하고 버전 충돌과 행 잠금을 비교 → 구독 단위 순서 보장과 시도별 응답 재생 선택 → 합성 경합에서 해지 부활·연체 오해소·중복 집계 각 0건 목표(추정, 미측정).

1. 왜? 기간별 고유 제약만 있는데도 해지와 연체가 충돌하는 순차 반례는 무엇인가?
2. 다른 방식이면? 누계 합산·최댓값·버전 재시도의 차이가 두 회차의 역순 성공에서 어떻게 드러나는가?
3. 장애 나면? 커밋 후 응답이 사라지고 다른 회차까지 종결됐을 때 첫 요청을 어떻게 안전하게 재생하는가?
