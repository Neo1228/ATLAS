# #1334 결제 복구 지연이 구독 청구서 생성으로 전파되는지 검증

- 상태: 실험 코드와 판정 도구 작성. 빌드·테스트·지연 주입·실험 측정은 **실행하지 않음**. [EXP-219 실행 절차](../03-experiments/EXP-219-billing-recovery-isolation.md) 참고.
- 추적: Refs #1334 · [이슈 원문](https://github.com/Neo1228/ATLAS/issues/1334) · `main@5d9d63ac27686c341274003c651ff2b2214ff9a0`
- 실행 위치: `issue/1334-billing-recovery-isolation` 워크트리 루트. 수치 중 기존 코드·문서에 근거한 사실과 산식 이외의 실행 입력, 판정선, 표본 수는 모두 **추정·미측정**이다.

## 목적

**문제:** 결과가 불분명한 결제를 확인하는 일이 길어지면, 관련 없는 구매자도 구독 청구서를 예정 시각에 받지 못할 수 있다.

청구 지연이 쌓이면 구독 내역과 운영자가 보는 미발행 건수가 어긋난다. 이미 실행 경로는 분리됐지만, 실제 청구 지연이 줄었는지와 공용 DB에서 다시 막히는지는 별개 질문이다. 이 단계의 “받는다”는 조회 가능한 invoice가 DB에 커밋되는 시점까지다. 이메일 전송·자동 결제·매출 손실을 측정했다고 쓰지 않는다.

- 완료: 같은 코드·같은 데이터에서 공유/분리 × 무장애/지연의 네 조건을 반복한다. 청구서와 복구 작업을 모두 대사하고, 효과·무효과·미확정을 구분한다. 가설 기각도 유효한 실행 결과다.
- 범위 밖(Non-goals): 청구 로직·구독 정책·결제 처리 변경, DB 증설, 실결제·실제 Sandbox·실계정, 외부 장애 유도, 다중 인스턴스 용량·운영 SLA, PayPal 일일 대조와 만료 sweep 성능. 주문·청구 도메인의 공개 API·오류·GET·인증·스키마·마이그레이션 변경은 없다.

## 변경 범위와 추적

| 계약·기록 | 이 계획에 사용하는 근거 |
|---|---|
| [FR-017·BR-017/INV-014](../01-requirements/requirements-index.md) · [ADR-0038](../02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md) · [ADR-0047](../02-decisions/adr/ADR-0047-abandoned-approval-deadline.md) | 결제 결과가 불확실하면 임의로 완료·해제하지 않고 저장한 시도의 실제 상태를 대조한다. FR-017은 결제 측 근거이며 구독 지연 목표가 아니다. |
| [ADR-0136](../02-decisions/adr/ADR-0136-subscription-lifecycle-and-invoice-dunning.md) | ACTIVE 구독의 기간별 1건, 시점별 단가·수량 보존, invoice 생성 후 다음 기간으로 이동한다. 결제 수단 저장·자동 청구는 제외한다. |
| [D-290](../00-governance/decision-log.md) · [ADR-0196](../02-decisions/adr/ADR-0196-failure-propagation-isolation.md) · [EXP-217](../03-experiments/EXP-217-failure-propagation-verification.md) | [#1332](https://github.com/Neo1228/ATLAS/pull/1332)는 실행기 분리 외에도 실패 처리 등을 바꿨다. 과거 시험은 연결 구조 근거이지 지연 감소 실측이 아니다. |
| [ADR-0106](../02-decisions/adr/ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md) · [운영 가이드의 결제·환불 복구](../operations-guide.md) · [EXP-106](../03-experiments/EXP-106-scheduler-hikari-pool-starvation.md) | 복구 재시도 예산, DB 연결 대기·worker 진행 구분, 측정 오염 시 주장 제한을 따른다. 과거의 요청 포화 시험을 청구 지연 기준선으로 재사용하지 않는다. |
| [실제 provider 시험 규칙](../../load-tests/REAL_PROVIDER.md) · [변경 증거 기준](../00-governance/change-evidence-standard.md) · [실험 점검표](../03-experiments/experiment-checklist.md) | 실결제 대역을 부하 하네스로 복원하지 않는다. 허용된 **로컬 JUnit 통합 계약 시험** 안에서만 HTTP 응답 시각을 통제한다. 외부 결제 장애·운영 처리량으로 일반화하지 않는다. |

### 코드 근거(Fact)

1. [SubscriptionBillingScheduler.billDue](../../Atlas-application/src/main/java/com/atlas/application/service/SubscriptionBillingScheduler.java)는 `atlas.subscription.billing.enabled=true`에서만 활성화된다. [application.yml](../../Atlas-application/src/main/resources/application.yml)의 기존 기본값은 비활성, initial delay·fixed delay 각 1분, 배치 50이다. 예외를 잡아 warn만 남기므로 호출 반환과 성공을 구분한다. 분리됐다는 사실이 기본 배포에서 청구를 실행한다는 뜻은 아니다.
2. [SchedulingConfiguration](../../Atlas-application/src/main/java/com/atlas/application/config/SchedulingConfiguration.java)은 `paymentRecoveryTaskScheduler`와 `subscriptionBillingTaskScheduler`를 각각 1스레드로 만든다. `atlas.scheduling.enabled=false`면 자동 등록만 꺼지고 풀은 주입 가능하다. [SchedulingConfigurationTest](../../Atlas-application/src/test/java/com/atlas/application/config/SchedulingConfigurationTest.java)의 기존 시험은 이 스위치를 검증한다.
3. [PaymentRecoveryScheduler.poll](../../Atlas-application/src/main/java/com/atlas/application/service/PaymentRecoveryScheduler.java)은 `expireExhausted`·`resumeExpiredApprovalWaits` 후 한 번에 1건씩 점유해 기본 최대 10건을 순차 처리한다. `initial-poll-delay`는 2초, 반복은 1초다. `initial-delay` 30초는 복구 **등록** 지연으로 서로 다르다. 기본 lease(일정 시간 점유권) 60초, 최대 202회·미완료 점유 8회·24시간, 지수 지연 1초~15분이다.
4. [PaymentRecoveryRepository.resumeExpiredApprovalWaits](../../Atlas-payment/src/main/java/com/atlas/payment/repository/PaymentRecoveryRepository.java)는 만료된 승인 대기를 복구 대상으로 돌린다. `recoverPayment`가 [PaymentServiceImpl.resolveExpiredApproval](../../Atlas-payment/src/main/java/com/atlas/payment/service/impl/PaymentServiceImpl.java)을 거쳐 조회한다. [PayPalRestClient](../../Atlas-payment/src/main/java/com/atlas/payment/provider/paypal/PayPalRestClient.java)의 기본 연결/읽기 설정은 2초/10초다. 응답 지연 자체가 10초를 넘으면 단순 실행 대기와 재시도가 섞인다.
5. [SubscriptionServiceImpl.generateDueInvoices](../../Atlas-order/src/main/java/com/atlas/order/service/impl/SubscriptionServiceImpl.java)는 `@Transactional`에서 `clock.instant()`를 **먼저** 잡고 [findDueForBilling](../../Atlas-order/src/main/java/com/atlas/order/repository/SubscriptionRepository.java)으로 `ACTIVE AND nextBillingAt <= now`를 시각순으로 비관적 쓰기 잠금 조회한다. 허용 limit은 1~100이다. 같은 due의 ID 순서는 보장하지 않는다. [기간 존재 조회](../../Atlas-order/src/main/java/com/atlas/order/repository/SubscriptionInvoiceRepository.java)로 기존 행을 건너뛰더라도 기간을 전진시키며 반환값은 **조회한 구독 수**다. 성공 로그의 숫자는 신규 invoice 수가 아니다.
6. [SubscriptionInvoice](../../Atlas-order/src/main/java/com/atlas/order/persistence/entity/SubscriptionInvoice.java)의 `created_at`은 위 now다. [Subscription.advanceBillingPeriod](../../Atlas-order/src/main/java/com/atlas/order/persistence/entity/Subscription.java)는 이전 종료를 새 시작으로, 기존 종료+주기를 새 due로 쓴다. [V36](../../Atlas-application/src/main/resources/db/migration/V36__subscription_lifecycle.sql)에는 유일키 `subscription_invoice_unique_period(subscription_id, period_start)`와 부분 인덱스 `subscription_due_idx`가 있다. **현재 next_billing_at으로 과거 지연을 역산하지 않는다.**

## 근거와 설계

### 가정(Assumption)과 반증 기준

| 가정과 이유 | 관찰·반증 | 결정 |
|---|---|---|
| H1: 복구 1회가 오래 걸리면 한 스레드를 쓰는 청구 작업이 시작조차 못 한다. | A에서 실제 복구 poll이 청구 기준 시각 두 개 이상을 덮는지, 청구 시작 지연만 커지는지 본다. B에서도 동일하게 늦거나 A에 변화가 없으면 가설을 지지하지 않는다. | B는 현행을 유지한다. 추가 스레드 확대는 제안하지 않는다. |
| H2: 풀을 나눠도 청구 실행 후 공용 연결 또는 행 잠금 대기가 늘 수 있다. | B의 시작은 정시인데 커밋이 늦으면 연결 획득 시각·pending·timeout·DB 잠금과 비교한다. 별도 검출기 양성 대조 없이 단순 상관으로 확정하지 않는다. | 반복 지연이 확인된 경우에만 다음 시험의 병목을 연결과 잠금 중 하나로 좁힌다. |
| H3: 분리 비용은 활성 스레드 증가이며, 청구를 지키려고 복구가 밀려서는 안 된다. | 실행기 접두사별 실제 스레드 수, 복구 완료 수·최고 연령, 청구 누락·중복·기간 이동을 묶어 본다. | 청구만 빠르고 복구가 미종결이면 격리 성공이 아니다. |

### 대안 비교

- **선택:** 자동 스케줄 등록은 양쪽에서 끄고 실제 두 빈의 메서드를 실험 시각에 직접 예약한다. A만 청구 대상 실행기를 결제 복구용으로 교체한다. 실제 서비스·트랜잭션·DB·HTTP 프로토콜은 유지한다. 자동 등록과 차이가 있으므로 별도 계약 시험으로 annotation과 실행기 이름을 검증한다.
- 직전/직후 커밋 통째 비교는 쉽지만 여러 변경이 함께 들어가 인과 해석이 어렵다. 일반 실행기 스레드 증설이나 청구 전용 DB는 병목 자체와 연결 예산을 동시에 바꾸므로 검증 전에는 도입하지 않는다.
- 청구 메서드 앞에 인위적 sleep을 넣으면 원하는 지연은 만들지만 실제 복구 경로의 연결 반환·점유와 실행기 경합을 재현하지 못한다. 복구 GET 응답에만 지연을 둔다.

## 시각화

```mermaid
sequenceDiagram
    participant R as 복구 실행기
    participant P as 로컬 승인 조회 대역
    participant B as 청구 실행기
    participant D as 공용 DB
    R->>D: 만료된 승인 대기 재개, 작업 한 건씩 점유
    loop 합성 결제 건마다
        R->>P: 기존 주문 승인 상태 GET
        alt A 공유 스레드
            Note over R,B: 복구 poll 반환까지 청구 시작 불가
        else B 독립 스레드
            B->>D: 기한 도래 조회, 기간 잠금, 청구서 저장
            D-->>B: 커밋 시각 관찰
        end
        P-->>R: 여전히 승인 대기
        R->>D: 결제 종료와 소유자 반영
    end
    opt A에서 뒤늦게 청구 시작
        R->>D: 청구서 저장과 기간 전진을 함께 커밋
    end
    Note over R,D: 양쪽 모두 고정 마감에 청구와 복구 결과를 대사
```

## 변경 요약과 구현 범위

**신규 파일**의 Java 경로 기준은 `Atlas-application/src/test/java/com/atlas/`다. 애플리케이션 구현·운영 설정은 바꾸지 않는다.

| 순서 | 파일·범위 | 구체적 구현과 합격 조건 |
|---|---|---|
| 1 | 신규 `application/config/BillingRecoveryWiringTest.java` | 기존 `SchedulingConfigurationTest`에 없는 계약만 추가한다. `@Scheduled.scheduler` 값과 별도 빈, 각 풀 크기 1, 자동 등록 off일 때 수동 실행 가능 여부를 검증한다. 기본값과 실험값이 다른 지점을 출력한다. |
| 2 | 신규 `payment/BillingRecoveryIsolationIntegrationTest.java` | [PayPalIntegrationTestSupport](../../Atlas-application/src/test/java/com/atlas/payment/PayPalIntegrationTestSupport.java)를 상속한다. `@SpringBootTest`와 실험 전용 PostgreSQL 18.6 Testcontainer를 사용한다. 실제 스케줄러·서비스·JdbcTemplate·MeterRegistry·실행기 두 개를 주입한다. `@EnabledIfEnvironmentVariable`로 장시간 시험만 opt-in하고 일반 check에서 실행된 것처럼 쓰지 않는다. |
| 3 | 같은 통합시험과 신규 `payment/BillingRecoveryTimeline.java` | `start, finish, failure, due, thread, queue, dbWait, commit`을 UTC 시각과 단조 시계 경과로 분리한다. 실행기에서 청구 호출을 감싸되 DB 결과로만 성공 판정한다. 외부 관찰자는 애플리케이션 풀을 쓰지 않고 독립된 읽기 전용 JDBC 연결 1개를 쓴다. |
| 4 | [PayPalIntegrationTestSupport](../../Atlas-application/src/test/java/com/atlas/payment/PayPalIntegrationTestSupport.java)의 테스트 전용 선택 지연 | 기존 `holdNextCreateOrder`와 `FX_STUB_LATENCY_MS`는 원하는 지점이 아니다. `GET /v2/checkout/orders/{id}`의 지정된 합성 주문에만 1회 적용되는 `delayNextOrderLookup(id, duration)`을 추가한다. 기존 응답에 `MockResponse.setHeadersDelay`를 적용하고 준비·해제 시 지연 집합을 초기화한다. 무관한 주문·POST·토큰·환율은 지연시키지 않는다. 대역 반환 시각이 아니라 클라이언트 완료도 기록한다. |
| 5 | 신규 `Atlas-application/src/test/resources/billing-isolation/audit.sql` | 실험용 기대값 CTE와 아래 대사식을 사용한다. 실험 DB에서만 시작 시 `track_commit_timestamp=on`을 적용한다. [공유 컨테이너](../../Atlas-application/src/test/java/com/atlas/support/SharedPostgresContainer.java)는 클래스별 DB를 공유 서버에 만들므로 전역 설정을 바꾸지 않는다. |
| 6 | 신규 `Atlas-application/src/test/experiments/billing_isolation.py`, `test_billing_isolation.py` | Python 표준 라이브러리로 `matrix/report` 실행·분석. 실행마다 별도 Gradle test JVM·고유 결과 경로, fixture 수·활성화·누락·시간 검증을 강제한다. XML에 skipped만 있거나 결과 파일이 없으면 실패한다. 자원·시작 순서·배제 사유를 저장한다. |
| 7 | [EXP-219](../03-experiments/EXP-219-billing-recovery-isolation.md) | 판정법과 한계만 작성했다. 실측 후 회차별 실제 관찰과 대사를 남긴다. 정책 변경이 없어 신규 ADR은 없다. |

구현 시 경계를 분리했다. 준비는 `BillingRecoveryFixtures`, DB 대사는 `BillingRecoveryAudit`, 고정 시각 배치·주입 대조·컨텍스트 재시작은 각각 `BillingRecoveryBatchIntegrationTest`, `BillingRecoveryControlsIntegrationTest`, `BillingRecoveryRestartIntegrationTest`다. 실제 APPLY 완료 후에는 기존 `complete`가 멱등 true를 반환하므로 이전 점유자 거절은 **새 소유자가 작업 중일 때** 검증한다. 무장애 p95가 20초를 넘으면 비교를 보류하며, 관측 오류만 같은 순서로 1회 다시 시도한다(추정 규칙). 자동 스케줄과 실제 배포 설정은 바꾸지 않았다.

### 고정 실험 설정(추정)

- `atlas.scheduling.enabled=false`, `atlas.subscription.billing.enabled=true`, `atlas.payment.recovery.worker.enabled=true`로 빈은 생성하되 자동 호출은 차단한다. `atlas.subscription.billing.poll-interval=PT10S`, `batch-size=50`, `atlas.payment.recovery.initial-delay=PT0S`(준비 시 신속하게 승인 대기로 보내기 위함), 복구 poll 1초·배치 10·lease 60초, `spring.datasource.hikari.maximum-pool-size=10`, `connection-timeout=500`ms를 명시한다. JDBC에 lock timeout 5초·statement timeout 30초를 명시하고 실제 설정을 조회한다.
- `paypalTestProperties`로 PayPal·ECOS가 모두 loopback인지 검증한다. 환경의 별도 capture URL·실제 공급자 URL이 유효하면 시작을 거부한다. `FX_STUB_LATENCY_MS`를 비운다. 별도 자격증명, 외부 호출, `load-tests/payment-failover` 재활성화는 없다. 격리 시험은 거래량 성능 시험이 아니다.
- 조건 A0·B0=지연 0, A1·B1=지정한 8건의 GET 응답별 3초 지연. **계산** 순차 지연 합계 24초, 각 응답은 10초 읽기 제한 미만이다. `ThreadPoolTaskScheduler.scheduleWithFixedDelay(task, firstInstant, delay)`를 쓰고 `paymentRecoveryTaskScheduler`에 복구를 등록한다. A의 청구는 같은 빈, B의 청구만 `subscriptionBillingTaskScheduler`에 등록한다. 두 실행기의 thread 이름과 실제 작업을 검증하고 등록 객체를 `finally`에서 취소·종료 대기한다.

## 검증

### 재현 순서와 시간축(추정)

1. 새 테스트 DB와 정상 응답으로 한 번 예열한다. 측정 대상과 겹치지 않는 식별자를 쓰고, 예열 복구·청구 잔량이 0인지 확인한다. [기존 승인 이탈 시험](../../Atlas-application/src/test/java/com/atlas/payment/PaymentApprovalAbandonmentIntegrationTest.java)의 `awaitingApproval`은 private이므로 직접 호출하지 말고 생성 순서를 공용 테스트 fixture로 추출하거나 같은 서비스 API로 구성한다. `requireBuyerApproval()` 후 서로 다른 판매 상품·구매자 8개에 `예약 → checkouts.submit → worker.poll`을 거친다. 8건 모두 `AUTHORIZATION_PENDING / WAITING_FOR_BUYER`, 재고 각 1개 점유인지 검증한다. 대역 호출 카운터 기준점을 저장한다.
2. [SubscriptionIntegrationTest](../../Atlas-application/src/test/java/com/atlas/order/subscription/SubscriptionIntegrationTest.java)의 서비스 호출 순서로 월 30일, 단가 39,000원, 수량 2인 ACTIVE 구독 25건을 만든다. **계산** 청구서당 78,000원, 합계 1,950,000원은 합성 명목 금액이지 결제액이 아니다. PAUSED·CANCELLED와 미래 due인 ACTIVE 음성 대조도 별도로 둔다. PAUSED·CANCELLED에는 대상과 같은 D를 지정해 단순히 시간이 안 돼서 제외되는 혼동을 막는다.
3. DB UTC 시각에서 준비 여유 5초 뒤를 S로 고정한다. 같은 트랜잭션에서 측정 구독의 `current_period_start=D−30일`, `current_period_end=next_billing_at=D=S+3초`로 맞추고 구독 ID·기존 기간·금액·due를 별도 기대값으로 보관한다. 기존 결제의 `approval_expires_at=S−1초`로 조정한다. **S 전에 반드시 커밋**하며 시험 메서드 전체에 `@Transactional`을 걸지 않는다. 이후에만 8개 조회 지연을 등록한다.
4. 복구 첫 시작은 S, 청구 첫 수요 시각은 S+4초, 다음 기준선은 S+14초다. T=10초로 하고, 각 처리의 다음 실제 예약은 **직전 종료+T**이다. fixed delay에서는 막힌 동안 호출이 누적되지 않는다. A1에서 두 번 실행돼야 한다는 뜻이 아니라, 실제 복구 점유 구간이 정상이라면 청구 가능했을 두 시점과 겹쳤는지 검증한다. 별도 관찰 타이머로 기준선을 남기되 청구를 실행하지 않는다. B1에서 실제 청구가 그동안 시작되는지도 본다.
5. 복구 중 GET 횟수와 각각의 지연을 확인한다. D를 넘기는 poll이 두 기준 시점을 실제로 덮지 못하면 해당 조건은 주입 실패다. 복구 실제 시작과 S, 청구 실제 시작과 S+4초의 차이를 각각 보고한다. 마감 C=`S+24초+6T`(계산 84초)를 네 조건에 똑같이 적용한다. 실제 지연 종료 F가 계획과 다르면 `F+6T`까지도 추가 관찰하고, C와 실제 종료 기준을 **모두** 기재한다. C 뒤의 완료는 C의 누락을 지우지 못한다.
6. [PaymentRecoveryIntegrationTest](../../Atlas-application/src/test/java/com/atlas/payment/PaymentRecoveryIntegrationTest.java)처럼 job과 attempt를 연결한다. 복구 입력 8건은 8건 모두 `COMPLETED`, 결제 `VOIDED`, checkout·주문 `FAILED`, 재고 각 `available=1 / reserved=0 / claimed=0`, 매입·정산 분개 신규 0건을 기대한다. `COMPLETED`만 보고 결제 성공으로 해석하지 않는다. 구독 25건은 각 1건·OPEN, 시도 0, 현재 기간 시작 D·종료와 다음 due D+30일, 기존 실패 횟수 불변이다. 예정 외 발행·실제 자동 결제 호출은 0건이어야 한다.

### 측정과 원인 분리

- `D`는 초기 약정 시각, `tStart`는 청구 메서드 진입, `tModel`은 `invoice.created_at`, `tCommit`은 DB에서 읽은 신규 행의 `pg_xact_commit_timestamp(xmin)`, `tSeen`은 독립 연결로 처음 본 시각이다. JPA flush 이전 시각을 완료로 쓰지 않는다. 이 시험은 invoice를 발행 뒤 수정하지 않는다. 수정했다면 xmin이 달라지므로 별도 행 이벤트가 없는 한 해당 측정을 무효 처리한다.
- 주 지표 `tCommit−D`의 회차별 p50·p95·p99·최대값과 `tModel−D`, `tCommit−tModel`, `tStart−계획 시각`, `tSeen−tCommit`을 각각 남긴다. 25건은 한 배치로 커밋될 수 있으므로 25개 독립 표본으로 간주하지 않는다. p95는 nearest rank로 계산한 24번째, p99는 25번째다. 발행 누락 시 성공분 p95만으로 통과시키지 않는다.
- 측정 시작 전후 DB와 JVM의 시계 오차 상한 10ms(추정)를 검증한다. `SHOW track_commit_timestamp`가 꺼져 있거나 commit 시각 누락·역전이 관측되면 해당 회차는 시간 비교 제외다. 독립 관찰은 200ms마다(추정) autocommit으로 수행하며 미생성 최고 연령은 `max(관찰 시각−due)`, due 전과 잔량 0은 0으로 기록한다.
- 대사 SQL의 `expected`는 시험 코드가 **최초 상태를 읽고** typed VALUES로 바인딩한 기대집합이다. 아래 한 행을 25개로 확장한다. 처리 후 `subscription.next_billing_at`으로 D를 재구성하지 않는다. 마감 이후 조회 시 `by_cutoff=0`과 영구 누락을 구분한다.

```sql
WITH expected(subscription_id, period_start, due_at, cutoff) AS (
  VALUES (?::uuid, ?::timestamptz, ?::timestamptz, ?::timestamptz)
)
SELECT e.subscription_id, e.period_start, e.due_at,
       count(i.invoice_id) AS total,
       count(i.invoice_id) FILTER (
           WHERE pg_xact_commit_timestamp(i.xmin) <= e.cutoff) AS by_cutoff,
       min(i.created_at) AS model_time,
       min(pg_xact_commit_timestamp(i.xmin)) AS commit_time,
       min(i.amount_won) AS amount_won
FROM expected e
LEFT JOIN subscription_invoice i
  ON i.subscription_id=e.subscription_id AND i.period_start=e.period_start
GROUP BY e.subscription_id, e.period_start, e.due_at;
```

- 관측: 활성·유휴·대기·timeout은 Hikari 주 풀과 `hikaricp.connections.pending`·`hikaricp.connections.timeout`으로 기록한다. `atlas.payment.recovery.duration`, `atlas.payment.recovery.poll.failures`, `atlas.payment.recovery.approval.resumed`, `atlas.queue.claim.duration`, 복구 단계별 잔량·최고 연령을 함께 저장한다. `atlas-payment-recovery-`·`atlas-subscription-billing-` 스레드를 구분하고 GC 정지·DB lock 대기·연결 획득 시간을 맞춘다. 주 지표 수집은 복구 DB 조회를 유발하는 gauge의 고빈도 polling과 분리한다.
- 실험용 trace는 `run / condition / tick / stage / 시작·종료 / 결과`를 기록한다. 합성 식별자는 대사 파일에만 두고 지표에는 넣지 않는다. provider 원문·비밀번호·토큰은 남기지 않는다. 청구 미발행 최고 연령이 2T를 넘거나 금전·재고 불일치가 발생하면 즉시 표시하고 시간축과 DB 상태를 별도로 보존한다.

### 시험 표

| 구분 | 입력과 실행 | 기대 결과·불변식 | 판정·복구 |
|---|---|---|---|
| 정상 | A0·B0, 25건 같은 D, 승인 대기 8건 즉시 응답 | 25개 OPEN·기간 1회 전진, 결제 복구 8건 종결 | 시각과 대사 기준선. 대조부터 늦으면 원인 확인 전 비교 중단 |
| 지연·경합 | A1·B1, 지정된 8건만 각각 3초 지연 | 점유 구간 겹침 확인, B1은 다른 스레드에서 시작하는지 관찰 | 차이가 안 나면 가설 미확정, 실험 강도를 결과에 맞춰 조절하지 않는다. |
| due·배치 경계 | 별도 고정 Clock에서 D−1ms/D/D+1ms 호출. 49·50·51·250건을 각각 새 DB에 입력 | 이전은 0건, D부터 대상. 51건은 최대 50+1, 250건은 최소 5회 필요. 같은 시각 처리 순서 미지정 | 처리 수·유일 기간·다음 due 대사. 주 지연 표본과 분리 |
| 중복·순서 역전 | 두 독립 트랜잭션을 같은 구독에 동시에 진입, 종료 순서 반전. 기존 기간 invoice가 있는 상태로 재호출 | 기간당 1건·다음 기간 1회만 전진, 잘못된 성공 로그 대신 DB 검증 | 구독 잠금 대기·유일키 오류·잔여 due를 확인. 실패 시 새 기간을 임의 생성하지 않는다. |
| 부분 실패·롤백 | 격리된 시험 DB에서 특정 입력에만 실패하는 임시 검증 제약을 두고 flush 실패, 정상 조건 복원 후 다음 poll | 같은 배치의 invoice INSERT와 기간 전진 모두 rollback, 이후 1회만 발행 | `billDue`가 예외를 잡아도 DB 수량·warn으로 감지. 시험 DB 외 적용 금지 |
| 복구 시간 초과 | 별도 시험에서 GET 1건만 읽기 제한보다 늦게 응답, 다음 조회는 정상 | 응답 불명만으로 재고 해제·매입 없음, 동일 attempt의 재시도 또는 검토 분리 | attempt_count·available_at·작업 상태 추적, 실제 대조 후에만 종료 |
| 재시작·점유 만료 | 작업 점유 뒤 중단, 같은 DB를 유지한 채 시험 컨텍스트만 재기동. 이전 소유자의 완료 시도를 뒤늦게 보냄 | 만료 후 새 소유자만 처리, 오래된 완료는 거절. 재시작 전·후 동일 기간 중복 없음 | 기존 `onlyOneConcurrentWorkerClaimsAnOperationAndExpiredLeaseFencesStaleCompletion`과 대사. 실제 배포 이동은 #1337 범위 |
| 검출기 대조 | 지연 없는 별도 회차에서 시험 전용 연결로 풀을 한시 점유하거나 대상 행만 잠금. 두 요인은 별도 실행 | 연결 부족과 행 잠금에서 다른 관찰값. 한쪽에서만 지연되면 대응 신호 확인 | `finally`로 즉시 반환·rollback. 본 비교에 합산하지 않는다. |

### 표본·판정(추정 기준)

- 완전한 4조건을 **최소 5회**, 제안은 8회다. 조건 이름을 `1=A0, 2=A1, 3=B0, 4=B1`로 두고 `1243, 2314, 3421, 4132` 순서를 각 2회 쓴다. 시드 20261216으로 순서 블록만 섞는다. 입력 난수만 고정하고 운영 재시도 jitter는 덮어쓰지 않는다. DB·JDK·CPU/메모리·코드 해시·테스트 설정·진행 중인 다른 실험·GC·실행 순서를 남긴다. 동일 시각 다른 부하를 금지한다.
- 비정상 외부 접속, 회차 간 데이터 혼입, 시계 이상, 계획한 GET 미주입, 자동 등록 중복, 결과 파일·관측 누락은 해당 매트릭스 전체를 무효로 기록하고 같은 순서로 다시 수행한다. 청구 누락·복구 실패·공용 연결 대기·오류 로그는 **결과**이므로 제거하지 않는다.
- 각 매트릭스에서 `ΔA=p95(A1)−p95(A0)`, `ΔB=p95(B1)−p95(B0)`, 차분 `ΔA−ΔB`를 계산한다. 격리 지지 조건은 `ΔA≥10초`, `p95(B1)≤20초`, `ΔB≤5초`다. 개별 결과와 중앙값·범위·충족 횟수를 전부 보고한다. 모든 유효 매트릭스가 기준을 충족할 때만 일관된 격리로 판정한다. 각 조건에서 마감 누락·중복·금전·재고 이탈 0건 및 기대 복구 종결이 독립 필수 조건이다.
- A1 지연 자체가 재현되지 않으면 미확정이다. A1·B1 모두 늦으면 `시작 지연 → 연결 획득 → 행 잠금 → 커밋` 중 처음 벌어진 지점을 찾아 검출기 대조를 붙인다. B가 늦거나 복구가 악화되면 보호 기준 미달이다. 원인이 밝혀지기 전 풀 확대는 하지 않는다.

### 실행 명령과 증거

**현재 존재하는 빌드·시험**이다. JDK 25, 로컬 Docker를 사용한다. 아래 명령은 후속 검증용이다. [EXP-219 환경 정리](../03-experiments/EXP-219-billing-recovery-isolation.md#실행-순서)를 먼저 따른다.

```sh
BASE=5d9d63ac27686c341274003c651ff2b2214ff9a0
git diff --exit-code "$BASE" -- 'Atlas-*/src/main' build.gradle settings.gradle
unset ATLAS_TEST_SHARD FX_STUB_LATENCY_MS
java -version
docker version
./gradlew --no-daemon :Atlas-application:bootJar
./gradlew --no-daemon :Atlas-application:test --tests '*SchedulingConfigurationTest' --tests '*PaymentRecoverySchedulerTest'
ATLAS_TEST_FORKS=1 ./gradlew --no-daemon :Atlas-application:test --tests '*SubscriptionIntegrationTest' --tests '*PaymentApprovalAbandonmentIntegrationTest' --tests '*PaymentRecoveryIntegrationTest' --tests '*PaymentRecoveryRetryBudgetIntegrationTest'
```

**신규 시험·분석기 실행 명령**이다. 장시간 검증은 아래 반복 통합시험으로 한정한다. 실 PSP 부하 명령은 대상이 아니다.

```sh
RUN="$PWD/.local/out/issue-1334/$(date -u +%Y%m%dT%H%M%SZ)"
ATLAS_TEST_FORKS=1 ./gradlew --no-daemon :Atlas-application:test --tests '*BillingRecoveryWiringTest'
python3 -B -m unittest discover -s Atlas-application/src/test/experiments -p 'test_billing_isolation.py'
for n in 49 50 51 250; do
  ATLAS_TEST_FORKS=1 BILLING_BATCH="$n" ./gradlew --no-daemon :Atlas-application:test --rerun-tasks --tests '*BillingRecoveryBatchIntegrationTest' || break
done
ATLAS_TEST_FORKS=1 BILLING_CONTROLS=1 ./gradlew --no-daemon :Atlas-application:test --rerun-tasks --tests '*BillingRecoveryControlsIntegrationTest' --tests '*BillingRecoveryRestartIntegrationTest'
ATLAS_TEST_FORKS=1 BILLING_ISOLATION=1 BILLING_CONDITION=B1 BILLING_OUT="$RUN/pilot" ./gradlew --no-daemon :Atlas-application:test --rerun-tasks --tests '*BillingRecoveryIsolationIntegrationTest'
python3 -B Atlas-application/src/test/experiments/billing_isolation.py matrix --seed 20261216 --blocks 8 --out "$RUN"
python3 -B Atlas-application/src/test/experiments/billing_isolation.py report --out "$RUN"
./gradlew --no-daemon check
```

- `matrix`는 위 pilot과 같은 필터를 새 JVM마다 호출하고 `BILLING_CONDITION`·`BILLING_OUT`만 바꾼다. pilot은 표본에서 제외한다. 일반 `check`의 opt-in 시험 skip은 통과 증거가 아니다.
- 조건별 `manifest.json`, `timeline.csv`, `billing.csv`, `recovery.csv`, `pools.csv`, 필터링한 로그와 `Atlas-application/build/test-results/test/` 아래 해당 XML을 다음 실행 전에 복사한다. 보고서에는 회차별 부하·배제·한계와 실제 실험용 변경 SHA를 함께 남긴다.

## 위험·후속 작업

- 롤백: 예정 외 외부 요청 가능성, 결제·정산·재고 이탈 시 예약을 취소하고 대역의 대기를 해제한다. 진행 중인 트랜잭션 종료를 기다린 뒤 테스트 DB에서 두 업무를 각각 대사한다. 누락을 임의 INSERT하거나 결제 상태를 직접 완료 처리하지 않는다. 테스트 실행기·전용 컨테이너만 닫고 기존 스택·운영 설정은 건드리지 않는다.
- 선후행: [#1341](https://github.com/Neo1228/ATLAS/issues/1341)은 같은 구독·invoice 잠금과 상태 전이를 바꿀 수 있어 **변경 전** 이 기준선을 먼저 기록한다. [#1342](https://github.com/Neo1228/ATLAS/issues/1342)는 승인 복귀와 `PayPalIntegrationTestSupport`를 공유한다. GET 지연 훅과 승인 POST 횟수 계측을 구별한다. [#1337](https://github.com/Neo1228/ATLAS/issues/1337)의 재배포, [#1336](https://github.com/Neo1228/ATLAS/issues/1336)의 풀 조정, [#1344](https://github.com/Neo1228/ATLAS/issues/1344)의 환율 실패는 본 시간창에 섞지 않는다. 선행 코드 변경은 필요 없다.
- 미결(Open question): 결제 승인 대기 8건이 실제 하나의 poll 안에서 순차 GET을 모두 거치는가? 프로파일에서 기본 스케줄 등록이 정말 0인가? 두 번째 병목은 연결인가 잠금인가? pilot의 실제 thread·요청 타임라인·연결 획득 표본으로 먼저 답한다. 운영 주기 1분과 실제 결제사 분포에 대한 외삽은 하지 않는다.

## 검토 체크리스트

- [ ] 신규 통합시험은 명시적 opt-in에서만 실행되며 외부 통신과 구독 자동 매입이 없다.
- [ ] 공용/분리의 유일한 차이를 확인하고 실제 poll 겹침 및 주입 대상을 대사했다.
- [ ] 모델 시각·커밋·첫 관찰을 구분하고 마감 전 발행과 결제 복구 결과를 모두 검증했다.
- [ ] 격리 효과가 없거나 미확정이어도 배제 근거·추가 비용·관찰 한계를 EXP와 [검토 양식](../../.github/PULL_REQUEST_TEMPLATE.md)에 남겼다.

## RDD 기록

**이력서 한 줄 초안(예상·추정, 성과 미확정):** 결제 복구 지연이 정기 청구를 막을 위험 → 실행 대기와 공용 연결 경합을 구분 → 동일 코드의 네 조건 통합시험 선택 → 지연 주입 시 청구 p95 증가 5초 이내와 마감 누락·중복 0건 검증 목표.

1. 왜? 청구서의 생성 시각만으로는 구매자가 실제로 볼 때까지의 지연을 왜 설명하지 못하는가?
2. 다른 방식이면? 실행기를 분리하지 않고 공용 풀만 늘리면 어떤 비용과 원인 해석 문제가 생기는가?
3. 장애 나면? 복구 중 응답을 잃거나 청구 배치 일부가 실패했을 때 어떤 순서로 재처리와 중복 여부를 확인하는가?
