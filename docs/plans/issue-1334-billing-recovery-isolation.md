# #1334 결제 복구 지연이 구독 청구서 생성으로 전파되는지 검증

- 상태: 실험 코드와 판정 도구 작성, 빌드와 PostgreSQL 기능 계약 검증 완료, B1 기능 재현과 시각 증거 확인, 정식 pilot과 반복 지연 비교 미실행, [EXP-219 실행 절차](../03-experiments/EXP-219-billing-recovery-isolation.md)
- 추적: Refs #1334, [이슈 원문](https://github.com/Neo1228/ATLAS/issues/1334), `main@5d9d63ac27686c341274003c651ff2b2214ff9a0`
- 실행 위치: `issue/1334-billing-recovery-isolation` 워크트리 루트
- 수치 범위: 기존 코드의 값과 산식을 제외한 입력, 판정선, 표본 수는 **추정값**

## 목적

**문제:** 결과가 불분명한 결제를 확인하는 일이 길어질 때, 관련 없는 구독자의 청구서까지 늦게 도착할 위험

청구서 발행이 밀리면 구독 내역과 운영자가 보는 미발행 건수가 어긋난다. 이미 실행 경로를 분리했지만, 발행이 빨라졌는지와 공용 DB에서 다시 막히는지는 따로 확인해야 한다.

이 계획에서 청구서를 받는 시점은 조회 가능한 invoice가 DB에 커밋될 때다. 이메일 전송, 자동 결제와 매출 손실은 측정하지 않는다.

- 완료 기준: 같은 코드와 데이터로 공유/분리 × 무장애/지연 반복, 청구서와 복구 대사
- 판정: 효과와 무효과 또는 근거 부족 구분, 가설 기각도 유효한 결과
- 범위 밖(Non-goals): 발행 로직, 구독 정책, 결제 처리 변경과 DB 증설
- 제외 환경: 실결제, 실제 Sandbox, 실계정 및 외부 장애 유도
- 제외 측정: 다중 인스턴스 용량과 운영 SLA, PayPal 일일 대조와 만료 sweep 성능
- 유지 계약: 공개 API, 오류 응답, GET, 인증, 스키마와 마이그레이션

## 변경 범위와 추적

| 계약·기록 | 이 계획에 사용하는 근거 |
|---|---|
| [FR-017·BR-017/INV-014](../01-requirements/requirements-index.md), [ADR-0038](../02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md), [ADR-0047](../02-decisions/adr/ADR-0047-abandoned-approval-deadline.md) | 결제 결과 불명 시 저장한 시도의 실제 상태 대조, 임의 완료·예약 해제 금지, 구독 지연 목표와 구분 |
| [ADR-0136](../02-decisions/adr/ADR-0136-subscription-lifecycle-and-invoice-dunning.md) | ACTIVE 구독의 기간당 1건, 단가와 수량의 당시 값 보존, 발행 후 기간 전진, 결제 수단 저장과 자동 결제 제외 |
| [D-290](../00-governance/decision-log.md), [ADR-0196](../02-decisions/adr/ADR-0196-failure-propagation-isolation.md), [EXP-217](../03-experiments/EXP-217-failure-propagation-verification.md) | [#1332](https://github.com/Neo1228/ATLAS/pull/1332)의 실행기 분리와 실패 처리 변경, 과거 시험의 검증 범위는 구조에 한정 |
| [ADR-0106](../02-decisions/adr/ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md), [운영 가이드의 결제·환불 복구](../operations-guide.md), [EXP-106](../03-experiments/EXP-106-scheduler-hikari-pool-starvation.md) | 복구 재시도 예산, DB 연결 대기와 worker 진행 구분, 관측 오염 시 주장 제한, 과거 요청 포화 시험을 발행 지연 기준선에서 제외 |
| [실제 provider 시험 규칙](../../load-tests/REAL_PROVIDER.md), [변경 증거 기준](../00-governance/change-evidence-standard.md), [실험 점검표](../03-experiments/experiment-checklist.md) | HTTP 응답 시각 통제는 **로컬 JUnit 통합 계약 시험**에 한정, 실결제 대역의 부하 하네스 복원 금지, 외부 결제사 장애와 운영 처리량 일반화 제외 |

### 코드 근거(Fact)

**자동 등록.** [SubscriptionBillingScheduler.billDue](../../Atlas-application/src/main/java/com/atlas/application/service/SubscriptionBillingScheduler.java)는 `atlas.subscription.billing.enabled=true`에서만 활성화된다. [application.yml](../../Atlas-application/src/main/resources/application.yml)의 기존 기본값은 비활성, initial delay·fixed delay 각 1분, 배치 50이다. 예외를 잡아 warn만 남기므로 호출 반환과 성공을 구분한다. 분리됐다는 사실이 기본 배포에서 청구서를 발행한다는 뜻은 아니다.

**실행기:** [SchedulingConfiguration](../../Atlas-application/src/main/java/com/atlas/application/config/SchedulingConfiguration.java)은 `paymentRecoveryTaskScheduler`와 `subscriptionBillingTaskScheduler`를 각각 1스레드로 만든다. [SchedulingConfigurationTest](../../Atlas-application/src/test/java/com/atlas/application/config/SchedulingConfigurationTest.java)는 `atlas.scheduling.enabled=false`에서 자동 등록이 꺼지는지 검증한다. pool 주입과 수동 실행은 이번 `BillingRecoveryWiringTest`에서 확인한다.

**복구 주기와 처리 한도:** [PaymentRecoveryScheduler.poll](../../Atlas-application/src/main/java/com/atlas/application/service/PaymentRecoveryScheduler.java)은 `expireExhausted`와 `resumeExpiredApprovalWaits` 뒤 한 번에 1건씩 점유해 기본 최대 10건을 순차 처리한다. `initial-poll-delay`는 첫 조회까지 2초를 두며 이후 1초마다 실행한다. `initial-delay`의 30초는 조회가 아닌 복구 **등록** 지연이다.

기본 lease(일정 시간 점유권)는 60초다. 시도 최대 202회, 미완료 점유 최대 8회와 24시간 한도를 적용하며 지수 지연은 1초~15분이다.

**승인 만료 조회.** [PaymentRecoveryRepository.resumeExpiredApprovalWaits](../../Atlas-payment/src/main/java/com/atlas/payment/repository/PaymentRecoveryRepository.java)는 만료된 승인 대기를 복구 대상으로 돌린다. `recoverPayment`가 [PaymentServiceImpl.resolveExpiredApproval](../../Atlas-payment/src/main/java/com/atlas/payment/service/impl/PaymentServiceImpl.java)을 거쳐 조회한다. [PayPalRestClient](../../Atlas-payment/src/main/java/com/atlas/payment/provider/paypal/PayPalRestClient.java)의 기본 연결/읽기 설정은 2초/10초다. 응답 지연 자체가 10초를 넘으면 단순 실행 대기와 재시도가 섞인다.

**발행 트랜잭션.** [SubscriptionServiceImpl.generateDueInvoices](../../Atlas-order/src/main/java/com/atlas/order/service/impl/SubscriptionServiceImpl.java)는 `@Transactional`에서 `clock.instant()`를 **먼저** 잡고 [findDueForBilling](../../Atlas-order/src/main/java/com/atlas/order/repository/SubscriptionRepository.java)으로 `ACTIVE AND nextBillingAt <= now`를 시각순으로 비관적 쓰기 잠금 조회한다. 허용 limit은 1~100이다. 같은 due의 ID 순서는 보장하지 않는다. [기간 존재 조회](../../Atlas-order/src/main/java/com/atlas/order/repository/SubscriptionInvoiceRepository.java)로 기존 행을 건너뛰더라도 기간을 전진시키며 반환값은 **조회한 구독 수**다. 성공 로그의 숫자는 신규 invoice 수가 아니다.

**발행 및 기간 시각.** [SubscriptionInvoice](../../Atlas-order/src/main/java/com/atlas/order/persistence/entity/SubscriptionInvoice.java)의 `created_at`은 위 now다. [Subscription.advanceBillingPeriod](../../Atlas-order/src/main/java/com/atlas/order/persistence/entity/Subscription.java)는 이전 종료를 새 시작으로, 기존 종료+주기를 새 due로 쓴다. [V36](../../Atlas-application/src/main/resources/db/migration/V36__subscription_lifecycle.sql)에는 유일키 `subscription_invoice_unique_period(subscription_id, period_start)`와 부분 인덱스 `subscription_due_idx`가 있다. **현재 next_billing_at으로 과거 지연을 역산하지 않는다.**

## 근거와 설계

### 가정(Assumption)과 반증 기준

| 가정과 이유 | 관찰·반증 | 결정 |
|---|---|---|
| H1: 같은 스레드의 장기 복구에 따른 발행 시작 지연 | A의 복구 poll과 발행 기준 시각 두 개 이상의 겹침 및 시작 지연 비교, B도 같은 지연 또는 A 변화 0이면 반증 | B의 현행 구성 유지, 스레드 증설 제외 |
| H2: 실행기 분리 뒤에도 남는 공용 connection pool과 행 잠금 대기 | B가 정시에 시작했는데 커밋만 늦다면 연결 획득 시각, pending, timeout과 DB 잠금 대조. 단순 상관과 검출기 양성 대조 구분 | 반복 지연이 확인된 경우에만 연결과 잠금 중 다음 병목 후보 선정 |
| H3: 분리에 따른 활성 스레드 증가와 복구 처리 지연 가능성 | 접두사별 스레드 수와 복구 완료 수, 복구 최고 연령, 청구서 누락 및 중복과 기간 전진의 동시 관찰 | 복구 미종결 시 청구서 발행이 빨라도 실패 |

### 대안 비교

**선택: 실제 빈의 예약 대상만 교체.** 양쪽에서 자동 등록을 끄고 두 빈의 메서드를 같은 시각에 예약하되 A에서만 청구서 발행을 복구 실행기에 넣는다. 두 조건 모두 기존 서비스와 트랜잭션, DB 및 HTTP 계약을 유지한다. 자동 등록과 실험의 차이는 별도 시험에서 annotation과 실행기 이름으로 확인한다.

**비교 제외: 전후 커밋과 자원 확대.** 전후 커밋에는 다른 장애 처리 변경도 들어 있어 원인을 구분하기 어렵다. 스레드 증설이나 발행 전용 DB는 병목과 연결 예산을 함께 바꾸므로 이번 비교 뒤에 검토한다.

**비교 제외: 발행 메서드 앞 대기.** 단순 sleep은 실제 복구 경로의 연결 반환·점유와 실행기 경합을 재현하지 못한다. 복구 중 GET 응답에만 지연을 둔다.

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
| 1 | 신규 `application/config/BillingRecoveryWiringTest.java` | 기존 `SchedulingConfigurationTest`와 구분되는 `@Scheduled.scheduler` 이름, 별도 빈, 각 pool 크기 1, 자동 등록 off에서 수동 실행 가능 및 차이 출력 |
| 2 | 신규 `payment/BillingRecoveryIsolationIntegrationTest.java` | [PayPalIntegrationTestSupport](../../Atlas-application/src/test/java/com/atlas/payment/PayPalIntegrationTestSupport.java) 상속, `@SpringBootTest`와 실험 전용 PostgreSQL 18.6. 실제 스케줄러, 서비스, JdbcTemplate, MeterRegistry와 실행기 2개 사용, `@EnabledIfEnvironmentVariable` opt-in, 일반 check 건너뜀은 증거 제외 |
| 3 | 같은 통합시험과 신규 `payment/BillingRecoveryTimeline.java` | `start, finish, failure, due, thread, queue, dbWait, commit`의 UTC와 단조 경과 구분, DB 결과로 성공 판정, 외부 관찰자에 독립 읽기 전용 JDBC 연결 1개 |
| 4 | [PayPalIntegrationTestSupport](../../Atlas-application/src/test/java/com/atlas/payment/PayPalIntegrationTestSupport.java)의 테스트 전용 선택 지연 | `holdNextCreateOrder`나 `FX_STUB_LATENCY_MS` 대신 합성 주문의 `GET /v2/checkout/orders/{id}`만 `delayNextOrderLookup(id, duration)`으로 1회 지연. `MockResponse.setHeadersDelay` 적용과 초기화, 기타 주문과 POST, 토큰, 환율의 지연 0건, 클라이언트 완료 기록 |
| 5 | 신규 `Atlas-application/src/test/resources/billing-isolation/audit.sql` | 실험용 기대값 CTE와 대사식, `track_commit_timestamp=on`은 전용 실험 DB에 한정, [공유 컨테이너](../../Atlas-application/src/test/java/com/atlas/support/SharedPostgresContainer.java)의 클래스별 DB·전역 설정 유지 |
| 6 | 신규 `Atlas-application/src/test/experiments/billing_isolation.py`, `test_billing_isolation.py` | Python 표준 라이브러리 `matrix/report`, 조건별 새 Gradle test JVM과 고유 결과 경로. 입력과 시계 검증, XML skip 및 산출물 누락 차단, 자원, 순서와 배제 사유 저장 |
| 7 | [EXP-219](../03-experiments/EXP-219-billing-recovery-isolation.md) | 판정 기준과 실행 근거, 한계 기록. 실측 뒤 회차별 대사 결과 추가, 정책 변경 0건으로 신규 ADR 제외 |

`BillingRecoveryFixtures`에서 데이터를 준비하고 `BillingRecoveryAudit`에서 DB를 대사한다. 고정 시각 배치는 `BillingRecoveryBatchIntegrationTest`, 주입 대조는 `BillingRecoveryControlsIntegrationTest`, 컨텍스트 재시작은 `BillingRecoveryRestartIntegrationTest`로 나눴다.

실제 APPLY 완료 후에는 기존 `complete`가 멱등 true를 반환하므로 이전 점유자 거절은 **새 소유자가 작업 중일 때** 검증한다. 무장애 p95가 20초를 넘으면 비교를 보류하고 관측 오류만 같은 순서로 1회 다시 시도한다(추정 규칙). 자동 스케줄과 실제 배포 설정은 바꾸지 않았다.

### 고정 실험 설정(추정)

- 실행 스위치: `atlas.scheduling.enabled=false`, `atlas.subscription.billing.enabled=true`, `atlas.payment.recovery.worker.enabled=true`, 빈 생성과 자동 예약 차단
- 발행: `atlas.subscription.billing.poll-interval=PT10S`, `batch-size=50`
- 복구: 준비 시 승인 대기 신속 등록용 `atlas.payment.recovery.initial-delay=PT0S`, poll 1초와 배치 10개, lease 60초
- DB: `spring.datasource.hikari.maximum-pool-size=10`, `connection-timeout=500`ms, JDBC lock timeout 5초·statement timeout 30초 실제값 확인
- 외부 호출 차단: `paypalTestProperties`의 PayPal과 ECOS가 loopback인지 확인
- 실험 환경 제외: 실제 URL과 별도 capture URL, `FX_STUB_LATENCY_MS`, 별도 자격증명 또는 `load-tests/payment-failover` 재활성화
- 지연: A0와 B0는 0초, A1과 B1은 지정 GET 8건에 각각 3초, **계산** 순차 지연 24초 및 응답별 10초 읽기 제한 이내
- 예약: `ThreadPoolTaskScheduler.scheduleWithFixedDelay(task, firstInstant, delay)`, 복구와 A의 발행은 `paymentRecoveryTaskScheduler`, B의 발행만 `subscriptionBillingTaskScheduler`
- 예약 확인과 종료: 실제 thread와 작업 확인, `finally`에서 취소 후 종료 대기

## 검증

### 재현 순서와 시간축(추정)

**웜업과 승인 대기.** 새 테스트 DB에서 정상 응답으로 웜업을 한 차례 한다. 측정에 쓰지 않는 식별자를 택해 웜업 복구와 청구서 미발행 잔량이 모두 0인지 확인한다.

[기존 승인 이탈 시험](../../Atlas-application/src/test/java/com/atlas/payment/PaymentApprovalAbandonmentIntegrationTest.java)의 `awaitingApproval`은 private이라 직접 호출하지 않고 시험용 fixture 또는 같은 서비스 API로 준비한다. `requireBuyerApproval()` 후 서로 다른 상품과 구매자 8개에 `예약 → checkouts.submit → worker.poll`을 거쳐 `AUTHORIZATION_PENDING / WAITING_FOR_BUYER`와 재고 각 1개 점유를 확인하고 대역 카운터의 기준점을 저장한다.

**구독 데이터와 음성 대조.** [SubscriptionIntegrationTest](../../Atlas-application/src/test/java/com/atlas/order/subscription/SubscriptionIntegrationTest.java)의 서비스 호출 순서를 따라 월 30일, 단가 39,000원, 수량 2인 ACTIVE 구독 25건을 만든다. **계산** 청구서당 78,000원, 합계 1,950,000원은 합성 명목 금액이며 결제액에 넣지 않는다.

음성 대조는 PAUSED와 CANCELLED, 미래 due인 ACTIVE다. 상태와 기한의 영향을 구분하려고 PAUSED와 CANCELLED에도 대상과 같은 D를 지정한다.

**준비 트랜잭션.** DB UTC 시각에서 5초 뒤를 S로 고정한다. 같은 트랜잭션에서 구독의 `current_period_start=D−30일`, `current_period_end=next_billing_at=D=S+3초`를 맞춘다. 구독 ID와 기존 기간, 금액과 due는 따로 기대값으로 보관한다.

기존 결제의 `approval_expires_at=S−1초`로 조정한 뒤 **S 전에 반드시 커밋**하고 8개 조회 지연을 등록한다. 시험 메서드 전체에는 `@Transactional`을 걸지 않는다.

**독립 표식과 예약.** 복구 첫 시작은 S, 청구서 첫 발행 예정 시각은 S+4초, 다음 기준선은 S+14초다. T=10초로 하고, 각 처리의 다음 실제 예약은 **직전 종료+T**이다. fixed delay에서는 막힌 동안 호출이 누적되지 않는다. A1에서 두 번 실행돼야 한다는 뜻이 아니라, 실제 복구 점유 구간이 정상이라면 청구서 발행이 가능했을 두 시점과 겹쳤는지 검증한다. 별도 관찰 타이머로 표식만 기록하고 청구서는 발행하지 않는다. B1에서 실제 발행이 그동안 시작되는지도 본다.

**지연과 마감 대사.** 복구 중 GET 횟수와 각각의 지연을 확인한다. D를 넘기는 poll이 두 기준 시점을 실제로 덮지 못하면 해당 조건은 주입 실패다. 복구 실제 시작과 S, 발행 실제 시작과 S+4초의 차이를 각각 보고한다. 마감 C=`S+24초+6T`(계산 84초)를 네 조건에 똑같이 적용한다. 실제 지연 종료 F가 계획과 다르면 `F+6T`까지도 추가 관찰하고, C와 실제 종료 기준을 **모두** 기재한다. C 뒤의 완료는 C의 누락을 지우지 못한다.

**업무 상태 대사.** [PaymentRecoveryIntegrationTest](../../Atlas-application/src/test/java/com/atlas/payment/PaymentRecoveryIntegrationTest.java)처럼 job과 attempt를 연결한다. 복구 8건의 작업은 모두 `COMPLETED`, 결제는 `VOIDED`, checkout과 주문은 `FAILED`가 기대 상태다. 각 재고는 `available=1 / reserved=0 / claimed=0`이며 신규 매입과 정산 분개는 0건이어야 한다. `COMPLETED`만으로 결제 성공을 뜻하지는 않는다.

구독 25건은 각 OPEN 1건과 시도 0회가 기대값이다. 현재 기간 시작은 D, 종료와 다음 due는 D+30일이며 기존 실패 횟수는 유지한다. 예정에 없던 발행과 실제 자동 결제 호출은 각각 0건이어야 한다.

### 측정과 원인 분리

**관찰 시각의 정의.** `D`는 초기 약정 시각, `tStart`는 청구 메서드 진입, `tModel`은 `invoice.created_at`, `tCommit`은 DB에서 읽은 신규 행의 `pg_xact_commit_timestamp(xmin)`, `tSeen`은 독립 연결로 처음 본 시각이다. JPA flush 이전 시각을 완료로 쓰지 않는다. 이 시험은 invoice를 발행 뒤 수정하지 않는다. 수정했다면 xmin이 달라지므로 별도 행 이벤트가 없는 한 해당 측정을 무효 처리한다.

**통계와 표본.** 회차마다 주 지표 `tCommit−D`의 p50, p95, p99 및 최대값을 남긴다. `tModel−D`, `tCommit−tModel`, `tStart−계획 시각`, `tSeen−tCommit`도 따로 기록한다. 25건을 한 배치에서 커밋하면 서로 독립인 25개 표본이 아니다. nearest rank에서 p95는 24번째, p99는 25번째이며 누락이 있으면 성공분 p95만으로 통과시키지 않는다.

**시계 일치와 누락.** 측정 시작 전후 DB와 JVM의 시계 오차 상한 10ms(추정)를 검증한다. `SHOW track_commit_timestamp`가 꺼져 있거나 commit 시각 누락·역전이 관측되면 해당 회차는 시간 비교 제외다. 독립 관찰은 200ms마다(추정) autocommit으로 수행하며 미생성 최고 연령은 `max(관찰 시각−due)`, due 전과 잔량 0은 0으로 기록한다.

**기대집합과 마감.** 대사 SQL의 `expected`는 시험 코드가 **최초 상태를 읽고** typed VALUES로 바인딩한 기대집합이다. 아래 한 행을 25개로 확장한다. 처리 후 `subscription.next_billing_at`으로 D를 재구성하지 않는다. 마감 이후 조회 시 `by_cutoff=0`과 영구 누락을 구분한다.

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

- Hikari 관측: 활성 및 유휴 연결, 대기와 timeout, `hikaricp.connections.pending`과 `hikaricp.connections.timeout`
- 복구 관측: `atlas.payment.recovery.duration`, `atlas.payment.recovery.poll.failures`, `atlas.payment.recovery.approval.resumed`, `atlas.queue.claim.duration`, 단계별 잔량과 최고 연령
- 분리 관측: `atlas-payment-recovery-`와 `atlas-subscription-billing-` 스레드 구별, GC 정지와 DB 잠금 대기 및 연결 획득 시각 대조, 복구 gauge의 고빈도 polling 제외
- 실험 trace: `run / condition / tick / stage / 시작·종료 / 결과`, 합성 식별자는 대사 파일에 한정, provider 원문과 비밀번호 및 토큰 제외
- 이상 관측: 미발행 최고 연령 2T 초과 또는 금전·재고 불일치 즉시 표시와 DB 상태 보존

### 시험 표

| 구분 | 입력과 실행 | 기대 결과와 불변식 | 판정 및 복구 |
|---|---|---|---|
| 정상 | A0와 B0, 같은 D의 25건, 승인 대기 8건 즉시 응답 | OPEN 25개와 기간 1회 전진, 결제 복구 8건 종결 | 시각과 대사 기준선. 대조부터 늦으면 원인 확인 전 비교 중단 |
| 지연·경합 | A1과 B1, 지정된 8건만 각각 3초 지연 | 점유 구간 겹침, B1은 다른 스레드에서 시작 | 차이가 나지 않으면 가설 미확정, 실험 강도 사후 조정 금지 |
| due와 배치 경계 | 고정 Clock에서 D−1ms/D/D+1ms 호출, 49, 50, 51, 250건을 각각 새 DB에 입력 | 이전은 0건, D부터 대상. 51건은 최대 50+1, 250건은 최소 5회 필요. 같은 시각 처리 순서 미지정 | 처리 수와 유일 기간, 다음 due 대사. 주 지연 표본과 분리 |
| 중복·순서 역전 | 같은 구독에 독립 트랜잭션 두 개와 진입 순서 반전, 기존 기간 invoice가 있는 상태의 재호출 | 기간당 1건과 다음 기간 1회 전진, 성공 로그 대신 DB 검증 | 구독 잠금 대기와 유일키 오류, 잔여 due 확인, 새 기간 임의 생성 금지 |
| 부분 실패·롤백 | 격리된 시험 DB에서 특정 입력에만 실패하는 임시 검증 제약을 두고 flush 실패, 정상 조건 복원 후 다음 poll | 같은 배치의 invoice INSERT와 기간 전진 모두 rollback, 이후 1회만 발행 | `billDue`가 예외를 잡아도 DB 수량과 warn으로 감지. 시험 DB 외 적용 금지 |
| 복구 시간 초과 | 단일 GET에 읽기 제한 초과 지연, 다음 조회는 정상 | 응답 불명만으로 재고 해제나 매입 0건, 동일 attempt 재시도 또는 검토 분리 | attempt_count와 available_at, 작업 상태 추적, 실제 대조 후에만 종료 |
| 재시작·점유 만료 | 작업 점유 뒤 중단, 동일 DB와 새 테스트 컨텍스트, 이전 소유자의 뒤늦은 완료 | 만료 후 새 소유자만 처리, 오래된 완료 거절, 동일 기간 중복 0건 | 기존 `onlyOneConcurrentWorkerClaimsAnOperationAndExpiredLeaseFencesStaleCompletion`과 대사, 실제 배포 이동은 #1337 범위 |
| 검출기 대조 | 별도 무지연 회차에서 시험용 연결 점유와 행 잠금을 각각 실행 | 연결 부족에서 pool 대기, 행 잠금에서 DB 락 감지 | `finally`의 즉시 반환·rollback, 본 비교 표본 제외 |

### 표본·판정(추정 기준)

- 표본 단위: 네 조건을 갖춘 묶음, **최소 5회**·권장 8회, `1=A0, 2=A1, 3=B0, 4=B1`과 `1243, 2314, 3421, 4132` 순서 각 2회, 시드 20261216으로 묶음 순서만 무작위화
- 환경 고정: 입력 난수 고정과 운영 재시도 jitter 유지, 관찰 중 다른 부하 금지
- 환경 기록: DB와 JDK, CPU/메모리, 코드 해시와 설정, 동시 작업, GC 및 실행 순서
- 무효: 외부 접속이나 데이터 혼입, 시계 이상, GET 주입 누락, 자동 등록 중복 또는 증거 누락 시 묶음 전체 제외 및 동일 순서 재시도
- 결과 보존: 발행 누락, 복구 실패, 공용 연결 대기와 오류 로그
- 비교 수치: `ΔA=p95(A1)−p95(A0)`, `ΔB=p95(B1)−p95(B0)`, 차분 `ΔA−ΔB`, 각 묶음 기록과 전체 중앙값, 범위 및 기준 충족 횟수 보존
- 격리 지지: 모든 유효 묶음에서 `ΔA≥10초`, `p95(B1)≤20초`, `ΔB≤5초` 충족
- 업무 결과: 각 조건의 마감 누락과 중복, 금전과 재고 이탈 각각 0건, 기대 복구 종결
- 반증과 진단: A1 지연 미재현은 미확정, A1과 B1의 동시 지연은 `시작 지연 → 연결 획득 → 행 잠금 → 커밋`의 첫 지점부터 대조 시험
- 보호 기준: B 지연이나 복구 악화 시 미달, 원인 확인 전 pool 확대 금지

### 실행 명령과 증거

기존 회귀 시험과 빌드는 아래 명령으로 다시 확인한다. [EXP-219 환경 정리](../03-experiments/EXP-219-billing-recovery-isolation.md#실행-순서) 뒤 JDK 25 환경과 로컬 Docker를 사용한다.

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

장시간 검증에는 아래 신규 통합시험과 분석기만 쓰며 실 PSP에 부하를 보내지 않는다.

```sh
ATLAS_LOCAL="$(git rev-parse --show-toplevel)/.local"
RUN="$ATLAS_LOCAL/out/issue-1334/$(date -u +%Y%m%dT%H%M%SZ)"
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

- 실행과 제외: `matrix`는 같은 pilot 필터와 조건별 새 JVM 사용, `BILLING_CONDITION`과 `BILLING_OUT` 교체, pilot과 일반 `check`의 opt-in skip은 판정 증거 제외
- 증거: `manifest.json`, `timeline.csv`, `billing.csv`, `recovery.csv`, `pools.csv`와 필터링한 로그, `Atlas-application/build/test-results/test/`의 정제 XML을 다음 조건 전 보존
- 기록: 조건별 부하와 배제 사유, 한계와 실제 실험 커밋 SHA

## 위험·후속 작업

- 롤백: 외부 요청 가능성, 결제나 정산 오류 또는 재고 이탈이 생기면 예약 취소와 대역 대기 해제, 진행 중 트랜잭션 종료 뒤 대사
- 종료 범위: 자체 실행기와 전용 컨테이너만 정리, 임의 INSERT 및 결제 완료 처리 금지
- 선후행: [#1341](https://github.com/Neo1228/ATLAS/issues/1341)의 구독·invoice 잠금과 상태 전이 변경 전 기준선 기록, [#1342](https://github.com/Neo1228/ATLAS/issues/1342)의 `PayPalIntegrationTestSupport` 공유 시 GET 지연과 승인 POST 계측 분리
- 동시 실험 제외: [#1337](https://github.com/Neo1228/ATLAS/issues/1337)의 재배포, [#1336](https://github.com/Neo1228/ATLAS/issues/1336)의 pool 조정, [#1344](https://github.com/Neo1228/ATLAS/issues/1344)의 환율 실패는 별도 시간대, 선행 코드 변경 0건
- 미결(Open question): 승인 대기 8건의 단일 poll 순차 GET, 프로파일의 자동 스케줄 등록 0건, 후속 병목의 연결과 잠금 구분
- 다음 대조: pilot에서 실제 thread, 요청 시간축과 연결 표본 대조, 운영 1분 주기나 실제 결제사로 외삽 금지

## 검토 체크리스트

- [ ] 명시적 opt-in에서 통합시험 실행, 외부 통신·구독 자동 매입 0건 확인
- [ ] 공용/분리의 실행기 차이 확인, 실제 poll 겹침과 주입 대상 대사
- [ ] 모델 시각과 커밋 및 첫 관찰 시각 분리, 마감 전 발행과 결제 복구 결과 확인
- [ ] 격리 판정과 무관하게 배제 근거, 추가 비용과 관찰 한계를 EXP와 [검토 양식](../../.github/PULL_REQUEST_TEMPLATE.md)에 기록

## RDD 기록

**이력서 한 줄 초안(예상·추정, 성과 미확정):** 결제 복구 지연이 정기 청구서 발행을 막는지 확인하는 네 조건 비교를 설계해 실행기 대기와 공용 연결 경합을 분리. 지연 주입 시 발행 p95 증가 5초 이내와 마감 누락 및 중복 0건 검증 목표

1. 청구서의 생성 시각만으로는 구매자가 실제로 볼 때까지의 지연을 왜 설명하지 못하는가?
2. 실행기를 분리하지 않고 공용 pool만 늘리면 비용과 원인 해석이 어떻게 달라지는가?
3. 복구 중 응답을 잃거나 청구서 발행 배치 일부가 실패하면 어떤 순서로 재처리와 중복 여부를 확인하는가?
