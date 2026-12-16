# #1337 순차 재배포 중 결제 요청과 복구 작업의 인계 검증

- 상태: ✓ 시험 도구 구현
- 기록: [EXP-222 검증 기록](../03-experiments/EXP-222-payment-drain-handoff.md), [이슈 #1337](https://github.com/Neo1228/ATLAS/issues/1337), Refs #1337
- 기준: `main@5d9d63ac27686c341274003c651ff2b2214ff9a0`

기본 설정과 과거 근거, 산식을 제외한 신규 표본과 시점, 자원 및 목표 수치는 모두 **추정**이다. 실제 실행 결과는 EXP-222에 따로 기록한다.

두 JVM이 같은 복구 일감을 볼 때 A가 첫 건을 점유한 직후 멈춘다. 수신과 신규 점유가 모두 중단됐는지 확인한 후 첫 건을 풀어 준다. A가 같은 `poll()` 반복문에서 둘째 건을 가져가는지는 요청 차단만으로 확인되지 않는다.

## 1. 해결할 문제와 판정

**서버를 한 대씩 교체할 때 이미 받은 결제의 응답이 사라지거나 진행 중인 복구 작업이 다음 서버에 제때 넘어가지 않을 위험이 있다.**

고객이 성공 응답을 받았는지, 승인과 매입이 몇 번 반영됐는지, 주문과 재고 및 원장이 언제 일치했는지를 따로 확인한다. 뒤늦게 결제가 맞아도 응답을 잃은 건은 실패다. 요청 재전송 횟수가 곧 중복 청구 횟수는 아니다.

| 구분 | 통과선(추정 목표) |
|---|---|
| 정상 교체 | 수신 제외 확인 뒤 구 노드 신규 수락 0건, 점유 중지 확인 뒤 신규 점유 0건 |
| 종료 한도 | TERM부터 종료까지 45초 이내, 의도하지 않은 강제 종료 및 수락 후 응답 유실 0건 |
| 잘못된 재합류 | readiness 또는 실제 요청 경로 중 하나라도 실패하면 다음 교체 0회, 정상 노드 유지 |
| 끊김과 강제 종료 대조 | 의도한 응답 유실 별도 계수, 중복 금전 효과와 재고 초과 및 원장 불일치와 미분류 0건 |
| 회복 | 장애 해제부터 새 canary 연속 성공까지 60초 이내 탐색 목표, 기존 미결 해소 시간 별도 측정 |

새 canary가 성공해도 60초 lease(일정 시간 점유권)가 남은 미결 업무까지 복구됐다고 보지 않는다.

**Non-goals:** 운영 재배포, 실제 결제 및 Sandbox와 환율 호출, 복구 상한 임의 단축, 자동 환불 또는 수동 원장 수정은 범위 밖이다. 스케줄러 전체 재설계, #1342의 승인 중복 호출 자체 최적화, 비공개 배포 도구 도입 역시 제외한다. 실운영 무중단을 보장하는 실험이 아니다.

## 2. 사실, 가정 및 미결

### Fact: 설정과 실행 경로

**종료 시간.** [application.yml](../../Atlas-application/src/main/resources/application.yml) 5, 31–34행은 graceful 종료의 **단계별** 시간 한도를 30초로 지정한다. [SchedulingConfiguration](../../Atlas-application/src/main/java/com/atlas/application/config/SchedulingConfiguration.java)의 `paymentRecoveryTaskScheduler`는 스레드 1개를 쓴다. `waitForInFlightTasks`는 진행 작업 대기와 풀별 10초를 설정한다. [compose.yaml](../../compose.yaml) 95–96행의 application 유예는 45초다. `30+10=40`은 전체 종료 보장과 다르다.

**수신.** [관측 프로필](../../Atlas-application/src/main/resources/application-observability.yml)의 관리 포트는 8081이며 기본 loopback이다. Readiness는 `readinessState,db`를 검사한다. 실제 업무 라우팅과 점유 중지까지 보장하지는 않는다. [ADR-0189](../02-decisions/adr/ADR-0189-scale-out-lifecycle-and-lease-durability.md), [ADR-0191](../02-decisions/adr/ADR-0191-platform-config-recovery-and-observability.md), [EXP-210](../03-experiments/EXP-210-scale-out-durability-verification.md)도 설정과 실측을 구분한다.

**결제 진입.** [BuyerCheckoutController](../../Atlas-application/src/main/java/com/atlas/application/controller/order/BuyerCheckoutController.java)의 `POST /api/checkouts/{id}/payment`는 checkout ID로 진입한다. `GET .../payment/return?token=...`은 상태가 바뀌는 승인 복귀이며 **조회용 GET이 아니다**. 상태는 `GET /api/checkouts/{id}`로 읽고, 필요 시 `POST .../reconcile`에 `Idempotency-Key`를 붙인다.

**결제와 주문 적용.** [CheckoutPaymentServiceImpl](../../Atlas-order/src/main/java/com/atlas/order/service/impl/CheckoutPaymentServiceImpl.java) 222–310, 533행 이후의 `completeApproval → reconcile → claimBeforeCapture → applyPaymentResult`를 추적한다. 원격 예약에서 claim 결과가 불명이면 매입을 앞당기지 않는다. [PaymentServiceImpl](../../Atlas-payment/src/main/java/com/atlas/payment/service/impl/PaymentServiceImpl.java) 66–110, 157–218행의 호출 점유 기한 기본 산식은 `(2+10)×3+5 = 41초`다. **호출을 점유하지 않는 승인 복귀도 있다.** 실제 `provider_call_claim_until`을 기록한다.

**복구 주기.** [PaymentRecoveryScheduler](../../Atlas-application/src/main/java/com/atlas/application/service/PaymentRecoveryScheduler.java) 163–228행의 `poll`은 기동 뒤 최초 2초, 이후 fixed delay 1초다. `expireExhausted → resumeExpiredApprovalWaits → claimNextDue(1, ...) → process`를 실행하며 한 배치에서 최대 10건을 한 건씩 가져온다. **30초는 신규 일감의 초기 가용 지연**이며 첫 poll과 다르다.

**인계.** [PaymentRecoveryRepository](../../Atlas-payment/src/main/java/com/atlas/payment/repository/PaymentRecoveryRepository.java) 159–224, 250–276, 505–538행에서는 `PENDING`과 `available_at ≤ CURRENT_TIMESTAMP` 조건을 충족한 행이 대상이다. `lease_until`이 없거나 만료된 행을 `FOR UPDATE SKIP LOCKED`로 점유하며, 이전 토큰이 남았으면 재점유 시 `abandoned_claim_count`가 증가한다. `complete`는 이미 APPLY 단계에서 COMPLETED인 경우에도 참을 반환한다. 반환값만으로 소유권을 증명하지 않는다.

**장기 실패.** [ADR-0038](../02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md), [ADR-0106](../02-decisions/adr/ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md), [운영 가이드](../operations-guide.md)의 결제 복구 기준을 따른다. 기본 lease 60초, backoff 1초~15분, 재시도 한도 24시간이다. 총 점유 상한 202회, 버려진 점유 상한 8회다. `WAITING_FOR_BUYER`는 승인 전 자동 재요청 대상이 아니다.

**금전 기준.** [FR-017·BR-017·INV-014 및 FR-037](../01-requirements/requirements-index.md)에 따라 고정한 환율과 금액, 통화가 일치하는 확정 결과만 반영한다. 응답이 불명이면 먼저 조회하고, 재시도로 별도의 금전 효과가 생기지 않는지 확인한다.

**과거 하네스.** [EXP-146](../03-experiments/EXP-146-two-instance-chaos-slo-matrix.md)은 두 노드 직행 후 재기동을 시나리오당 1회 실행했으나 수신 제외는 재현하지 않았다. [stack.sh](../../load-tests/chaos/stack.sh) 17–18행은 이미 `exit 2`다. 그 아래 약 10초 뒤 강제 종료 및 일반 health 기준 재기동 코드는 **과거 비교 설명**이지 현재 실행되는 기준선이 아니다.

### Assumption: 증상에서 반증까지

| 가정 | 구분 실험 | 기각 조건 |
|---|---|---|
| H1. 기존 연결에서 수신 제외 반영 지연 | 신규 연결과 같은 keep-alive 연결의 제외 확인 뒤 구 노드 도착 횟수 비교 | 두 조건에서 도착 0건, 다른 구간에서 손실 |
| H2. 시작한 poll 내부의 추가 점유 | 첫 건 처리 중 수신 제외, 둘째 건을 due로 만든 뒤 구 노드의 중단 확인 이후 커밋 검사 | 새 노드가 모두 가져간 해당 조건 |
| H3. 외부 효과 뒤 응답 유실과 적용 전 종료의 복구 경로 차이 | 모의 매입 뒤 응답 유실과 `CAPTURED` 저장 뒤 주문 적용 전 중지의 분리 | 전자의 상태 대조와 후자의 새 매입 없는 적용 구분 실패 |
| H4. 인계 대신 한 대에 남은 부하가 원인 | 교체 없이 한 대만 수신하는 대조, A/B 간 같은 풀과 도착률 | 단일 노드에서 같은 지연 또는 오류 발생 시 인계 원인 가설 기각 |

### Open question과 실행 경계

[REAL_PROVIDER](../../load-tests/REAL_PROVIDER.md)는 결제 대역을 **단위 및 통합 계약 시험에만 허용**하고 기존 결제 부하와 장애 하네스를 중단했다. P는 JUnit 프로토콜 및 수명주기 통합 시험으로 한정한다. L은 **결제 진입 이전**의 비결제 로컬 부하다. 같은 결제 대역으로 대량 부하를 우회하지 않는다. 결제 포함 실부하 p99는 별도 정책 및 실행 범위 승인 전까지 검증 범위 밖이다.

운영 분산기의 제외 전파, 연결 처리 시간, 종료 코드 정책은 미상이다. 시험 라우터의 제외 확인과 구 JVM의 마지막 수락을 함께 기록한다. JVM의 SIGTERM 코드 하나로 정상 정리를 판정하지 않는다.

운영 점유 중지 신호 방식은 시험으로 필요성부터 가른다. 수신 제외만으로 충분하면 관리 API나 영속 상태를 새로 두지 않는다.

## 3. 제안과 대안

| 조건 | 절차 | 판정 |
|---|---|---|
| A 기준선 | 같은 두 앱, 라우터, 데이터와 제한 시간에서 별도 수신 제외 없이 TERM | 45초 감시와 요청 및 작업 대사는 B와 동일 |
| B1 최소안 | 분산기 대상 제외와 실제 제외 확인 후 TERM | 점유는 기존 수명주기만 사용, 모든 경계 충족 시 B1 선택 |
| B2 조건부 | B1에서 추가 점유 재현 시 노드별 수신 제외와 신규 점유 중단 확인 뒤 TERM | 기존 요청과 이미 점유한 작업의 종료 또는 영속 인계 허용 |

유예 연장만으로 마지막 신규 유입을 막지는 못한다. 일괄 재시도로는 이미 매입한 결제를 구별하지 못한다. 전용 중앙 락과 새 큐는 기존 DB lease와 중복되고 실패 지점만 늘어나 우선 기각한다.

```mermaid
sequenceDiagram
    participant C as 구매자
    participant R as 시험 라우터
    participant A as 구 서버
    participant D as 업무·복구 저장소
    participant P as 통합 시험 대역
    participant B as 생존 서버
    C->>R: 승인 복귀
    R->>A: 업무 요청 전달
    A->>D: 시도와 복구 의도 확인
    A->>P: 기존 작업 식별자로 승인·매입
    R->>R: 대상 제외 확인, 새 요청은 B로
    A->>A: B2에서 신규 선점 중지 확인
    alt 응답 도착 및 적용
        P-->>A: 확정 결과
        A->>D: 금액 대조와 주문 적용
        A-->>C: 라우터를 통한 응답 완료
    else 외부 효과 후 연결 단절
        C->>B: 기존 checkout 상태 조회
        B->>D: 기한·임대 검증 후 선점
        B->>P: 같은 업무의 실제 상태 대조
        B->>D: 확정 결과 한 번만 반영
    end
    B->>B: 새 서버 준비와 실제 경로 확인 전 다음 교체 금지
```

### 중단 확인의 의미

A는 별도 중단 확인을 만들지 않으므로 TERM 이후 수신과 점유를 기준선으로 센다. B1은 수신 제외 뒤 TERM을 기준으로 신규 점유를 기록한다. 작업 점유의 사전 중단 증명이 필요하면 B2를 비교한다.

B1과 B2의 `t_exclude_ack`는 라우터 세대가 실제로 바뀌고 이전 세대의 배정 중 구간이 끝난 시각이다. 설정 요청 시각과는 다르며 진행 중 응답은 계속 반환한다. `t_request_stop`은 제외 확인과 이미 배정된 요청의 서버 진입 확인 중 늦은 시각이다. 두 시각 사이 늦은 도착도 따로 센다. 제외 확인 뒤 **새로 배정한** 요청이 한 건이라도 있으면 실패다.

`t_claim_stop`은 시작한 점유 트랜잭션이 커밋 또는 롤백 뒤 모두 끝나고 신규 점유에 진입하지 못한다는 확인이다. 플래그 설정으로 대체하지 않는다.

확인 이후 구 노드의 점유와 다른 정상 노드가 가져간 일감을 구분한다. `t_term`과 `t_exit`은 부모의 단조 시계로 기록하며 제외부터 종료까지의 전체 시간도 공개한다.

## 4. 후속 수정 위치와 구현 순서

저장소 루트 기준 `T`는 `Atlas-application/src/test/java/com/atlas`, `A`는 `Atlas-application/src/main/java/com/atlas/application`이다. 다음은 최초 계획의 수정 대상이며 실제 차이는 7절과 EXP-222에 남긴다.

### 4.1 단일 프로세스 기준 고정

[PaymentWorkflowCrashWindowIntegrationTest](../../Atlas-application/src/test/java/com/atlas/payment/PaymentWorkflowCrashWindowIntegrationTest.java)의 `intentCommittedBeforeProviderDispatchIsRetriedByTheDurableJob`, `persistedCaptureWithoutOwnerApplicationIsAppliedOnceByTheRecoveryWorker`를 먼저 실행한다. [PaymentRecoveryIntegrationTest](../../Atlas-application/src/test/java/com/atlas/payment/PaymentRecoveryIntegrationTest.java)의 기존 점유와 늦은 결과 회귀도 기준에 넣되 기존 단위 시험을 중복하지 않고 교체, 노드 경합, 고객 응답 추적만 추가한다.

### 4.2 P: 실제 프로세스 수명주기

신규 `T/payment/PaymentDrainProcessIntegrationTest.java`와 `PaymentDrainNode.java`를 같은 패키지에 둔다. 부모 JUnit이 `ProcessBuilder`로 JVM 2개를 시작한다. `Atlas-application/build.gradle`의 test 작업에서 `atlas.drain.classpath = sourceSets.test.runtimeClasspath.asPath`와 main 설정 디렉터리의 절대 경로를 전달하는 초기 계획이다. 실제 구현은 다른 통합 시험의 설정 혼입을 피하도록 자식 classpath를 제한한다.

자식은 [AtlasApplication](../../Atlas-application/src/main/java/com/atlas/AtlasApplication.java)을 기동한다. `spring.config.location`으로 main 설정을 지정해 시험용 YAML이 운영 기본값을 가리지 않게 한다. `observability` 프로필에 업무 포트와 관리 포트를 따로 둔다. 공통 시험 JWT 키와 동일 Testcontainers PostgreSQL을 쓰되 각 노드 ID는 별도로 부여한다. 포트와 가용성 및 기동 실효값을 확인한 뒤 측정한다.

### 4.3 경계별 입력 통제

신규 `T/payment/DrainScenarioDispatcher.java`는 [PayPalIntegrationTestSupport](../../Atlas-application/src/test/java/com/atlas/payment/PayPalIntegrationTestSupport.java) 451–465행의 loopback과 FX 시험 구성을 따른다. 부모만 대역을 소유하고 두 JVM에 같은 주소를 전달한다. 자식별 정적 맵을 공유하지 않는다.

요청 ID마다 `GET/authorize/capture/void` 수와 고유 효과 ID를 기록한다. 단가 및 통화와 응답 송신 확인도 호출별로 구별한다. 실제 키와 외부 주소를 상속하지 않고 localhost 이외 목적지는 시험 시작 전 거부한다. #1342의 `ApprovalScenarioDispatcher`가 합쳐졌다면 같은 계약을 확인하고 대역 중복을 피한다.

### 4.4 라우팅과 관찰

신규 `T/payment/DrainTestRouter.java`에서 시험용 loopback HTTP 라우터와 재사용 가능한 upstream 클라이언트 2개를 둔다. 요청마다 활성 노드 세대를 다시 읽고 헤더와 본문을 넘긴다. 자동 재시도와 리다이렉트, 캐시는 끈다. 제외된 노드에 이미 들어간 요청은 강제로 닫지 않고 같은 클라이언트 연결과 새 연결을 따로 표시한다.

[RequestCorrelationFilter](../../Atlas-application/src/main/java/com/atlas/application/filter/RequestCorrelationFilter.java)의 `X-Request-ID`와 시험 순번을 연결한다. 응답을 잃으면 시험용 서버 진입 로그로 보완한다. 자식 제어에는 부모 소유 로컬 파이프만 쓰고 외부 제어 API는 만들지 않는다.

### 4.5 동작 변경 전 기록

시험 전용 리스너가 준비 상태 변화와 종료 시작 및 완료를 기록한다. 각 pool 마감, `PaymentRecoveryService.claimNextDue` 반환, `process` 종료도 대상이다. 점유 및 적용의 실제 커밋은 별도 읽기 연결로 확인한다. 장벽은 트랜잭션 밖에 두어 보유한 잠금 때문에 다른 서버가 기다리는 인공 경합을 만들지 않는다. 경합 시험에서만 잠금 대기를 따로 주입한다.

### 4.6 B2: 증거가 있는 경우만 변경

B1에서 추가 점유가 재현되면 `A/service/PaymentRecoveryScheduler.java`의 `poll` 진입과 **각 claim 직전**에 수명주기를 검사한다. 후보 `A/service/PaymentRecoveryDrain.java`는 `RUNNING → QUIESCING → DRAINED`와 시작한 점유 수를 인스턴스마다 유지한다. 같은 임계 구역에서 구간 수를 늘리고 커밋 또는 실패 후 finally에서 줄인다.

외부 요청과 `process` 전체를 잠그지 않는다. 신규 진입이 막히고 시작한 점유도 0일 때만 확인 신호를 낸다. 진행 작업은 원래 토큰으로 완료하거나 기존 기한에 따라 회수한다. 앱 전체 공용 락이나 DB 행 강제 해제는 금지한다.

### 4.7 실제 운영 신호와 시험 신호 구분

시험에서는 부모가 제어 파이프로 B2를 호출한다. 운영 신호가 없으면 `ContextClosedEvent` 기반 차단을 먼저 비교하되 **TERM 이후**이므로 사전 확인과 동일하지 않다. TERM 이전 확인이 필요하다면 내부 제어 경로의 인증과 접근 범위, 유예 예산을 정하기 전에는 배포 가능으로 판정하지 않는다.

`A/config/SchedulingConfiguration.java`, `application.yml`, `application-observability.yml`, `compose.yaml`은 A/B에서 고정한다. 빠진 단계가 실측에서 드러나기 전에는 설정 상한, 외부 API, DB 스키마 또는 마이그레이션을 바꾸지 않는다.

### 4.8 L: 비결제 교체 부하

신규 `load-tests/rolling-drain/{run.sh,compose.yaml,router.py,traffic.js,observe.py,judge.py}`를 둔다. [기존 matrix](../../load-tests/chaos/matrix.py)의 시간창과 [checkout.js](../../load-tests/chaos/checkout.js)의 구매자별 장바구니 분리를 참고한다. [audit.py](../../load-tests/chaos/audit.py)의 재고 대조와 [slo.py](../../load-tests/chaos/slo.py)의 연속 성공 계산만 이식한다.

`stack.sh` 중단을 해제하거나 누락된 대역 파일을 복원하지 않는다. 폐기한 결제 분기와 섞지 않는다. 두 조건에서 같은 라우터를 사용하되 P와 L의 측정값은 합치지 않는다.

## 5. 입력, 장애 및 기대 결과

### P 통합 시험: 한 셀에 한 실패 지점

셀마다 구매자와 장바구니, checkout, 재고를 나눈다. 합성 단일 판매자 SKU 1개, 수량 1, 정가 10,000원은 추정 입력으로 두고 FX 응답은 고정한다. [결제 통화 기준](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md)에 따라 저장 USD 금액을 대조하고 실환율로 다시 계산하지 않는다. 운영 주문 복사도 하지 않는다.

| 셀 | 입력과 장애 | 기대 결과 및 핵심 증거 |
|---|---|---|
| P0 정상 | 장바구니 checkout과 RESERVED 확인, 결제 제출과 승인 복귀, 응답 완료 중 교체 | 생존 노드 PAID 조회, 매입과 정산 각각 한 번, 응답 본문 수신과 주문 적용 일치 |
| P1 승인 지연 | 승인 효과 후 2초 지연과 교체, 별도 셀은 기본 읽기 한도 10초를 넘는 12초 지연 | 전자는 정상 배출, 후자는 UNKNOWN 등 관측 상태부터 기존 결제 조회로 확정, ID별 요청 수와 효과 수 구분 |
| P2 매입 응답 유실 | 매입 효과 기록 직후 응답 연결 단절, 구 노드 종료, 생존 노드 조회 | 응답 실패 건 별도 계수, 확인 전 신규 금전 작업 0건, 같은 매입 ID와 원장 1건으로 수렴 |
| P3 점유 직후 | due 1건 커밋 뒤 장벽, 새 일감 1건 due 전환 뒤 제외와 중지, 장벽 해제 | 첫 건 완료 또는 영속 인계, 둘째 건은 구 노드에서 새 점유 0건, 토큰 지문과 배치 인덱스 대조 |
| P4 lease 만료와 순서 역전 | 소유 자식 종료 또는 정지, 만료 직전과 정각 및 직후 재시도, 이전 소유자 늦은 완료와 재예약 | 만료 전 탈취 0건, 만료 뒤 새 토큰 하나, 만료된 소유자의 덮어쓰기 0건 |
| P5 적용 전후 | 매입 확정과 `CAPTURED` 및 `APPLY/PENDING` 저장 뒤 주문 적용 전 중단, 별도 롤백 셀 | 재매입 0건, 주문과 재고 및 원장 반영, 중간 rollback의 절반 반영 0건 |
| P6 중복과 재시도 | 양쪽 서버에 승인 복귀 2개 동시 전달, 동일 callback 재도착 뒤 조회와 필요 시 같은 키 reconcile | 늦은 응답 뒤 PAID 유지, 효과와 매입 중복 0건, HTTP 순서와 금전 ID별 효과 확인 |
| P7 대기와 만료 | WAITING_FOR_BUYER에서 일시 중지, 별도 시계 시험의 `approval_expires_at` −1µs/정각/+1µs | 승인 대기 중 자동 승인 0건, 만료 뒤 provider GET과 미승인 종료 또는 확정 결제 구분 |
| P8 다중 장애 | 결과 저장 실패 뒤 lease 회수, 별도 셀에서 버려진 점유 7회와 현재 만료 1건 주입 | 결과 기록과 버려진 점유 분리, 8회에 NEEDS_REVIEW 및 ABANDONED_CLAIMS, 임의 재큐 금지 |
| P9 대체 노드 불량 | 새 JVM readiness 지연 또는 실제 API 오류 뒤 다음 노드 교체 시도 | 정상 노드 유지와 다음 TERM 0건, 관리 응답과 실제 업무 경로 및 라우팅 세대 확인 |

P1에서는 승인 ID별 처리 시간을 본다. P2에서는 대역 수신과 실제 효과, 클라이언트 단절 및 job 단계를 맞춘다. P3a는 생존 노드가 먼저 가져가도록 허용한다. 그 결과만으로 배치 내부 보호를 입증하지 않는다. P3b의 양성 대조에서 노드와 점유 커밋 순서, 배치 ID 및 중단 확인을 추가 대조한다.

P4에서는 DB 시각, 기존 및 신규 토큰 지문, abandoned 증가량과 실제 갱신 행을 기록한다. 이미 끝난 APPLY의 true 반환은 따로 분류한다. P5는 적용 전후 snapshot과 journal 잔액, 재고 보존을 본다. P6의 중복 승인 **요청 수**는 #1342로 분리하되 서버 로그와 실제 효과는 함께 남긴다. P7은 sweep 건수, P8은 오류 코드와 attempt_count, abandoned_claim_count 및 소유자를 확인한다.

#### P3b 배치 내부 양성 대조

생존 노드 B의 HTTP와 readiness는 열어 둔다. 첫 일감을 due로 만들기 전에 B의 `claimNextDue` 진입을 시험 장벽에서 막는다. 도달 신호 뒤 구 노드 A가 배치 인덱스 0에서 첫 일감을 점유해 커밋한다.

A의 첫 `process` 반환 직전, 처리 트랜잭션 바깥에서 두 번째 일감을 별도 트랜잭션으로 due로 커밋한다. 읽기 연결에서 PENDING과 가용 시각을 확인하고 lease가 없으며 재시도 및 나이 조건을 충족하는지 기록한다. 다른 점유자가 없다는 점도 대조한다. B의 DB 트랜잭션이나 잠금은 잡지 않는다.

A 수신 제외와 B2의 `t_claim_stop` 확인 뒤 첫 처리 반환 장벽을 해제한다. 양성 대조에서는 즉시 TERM을 보내지 않는다. 같은 `poll`의 인덱스 1 도달 또는 그 직전 건별 중단 검사에서의 종료가 시험 이벤트에 남아야 한다. A가 검사에서 중단하면 B를 풀어 동일한 둘째 일감의 B 점유 및 완료를 확인한다.

같은 데이터에 **배치 시작에서만 검사하는 시험 전용 변이**를 한 번 적용한다. B2 확인과 라우팅은 같고 인덱스별 검사만 생략한다. 이때 A의 두 번째 점유 커밋을 판정기가 실패로 잡지 못하면 본 시험 통과도 무효다.

A의 검사 미도달, B의 조기 진입, 관측 장벽 5초 초과(추정 시험 한도)는 무효 조건이다. B 장벽은 finally에서 해제한다. 통제 셀의 지연은 실제 인계 시간과 부하에 합산하지 않는다.

P4 동률은 같은 격리 DB 트랜잭션의 `CURRENT_TIMESTAMP`로 경계를 맞춘 repository 시험으로 분리한다. 실제 프로세스 시험의 시각 절삭으로 동률을 주장하지 않는다. P7과 P8의 긴 기한은 시계 또는 시험 행으로 조절하며 실제 24시간 관측으로 보지 않는다. P4와 P8의 강제 종료는 부모가 기동하고 실행 ID 및 PID가 일치하는 자식만 대상으로 한다.

### L 비결제 부하: 수신과 종료의 독립 검증

| 셀 | 입력과 단계 | 기대 결과와 측정 |
|---|---|---|
| L0 단일 앱 대조 | 두 노드 중 한 대만 수신, 제안 도착률로 180초 | 교체 없이도 오류, 대기 또는 drop 발생 시 A/B 모두 같은 낮은 도착률로 재실행, 원래 실패 조건 공개 |
| L1 연결 재사용 | 새 연결과 기존 연결 각각 절반, +45초 A 제외와 교체, 대체 노드 확인 뒤 +120초 B 교체 | 제외 뒤 기존 연결의 신규 업무도 생존 노드로 전달, 건별 종료 시간과 오류율, p99, 완료율 분리 |
| L2 부분 실패와 되돌리기 | 교체 노드에만 DB 준비 실패 또는 업무 canary 실패, 생존 노드의 부하 유지 | 다음 교체 0건, 인증과 readiness 및 기동 실패 사유 구분 |
| L3 한도 음성 대조 | 정상 45초와 별도로 과거 10초 직행 조건 재현, 다른 셀은 진행 요청 45초 초과 정지 | 자발 종료와 의도적 기한 초과 분리, 강제 종료 조건의 손실 공개 및 정상 조건 집계 제외 |

### 업무 단위 결산

라우터는 `runId, seq, generation, node, route, acceptedAt, responseEnd, status, disconnect`를 기록한다. 서버는 `entered, committed, responseCommitted, claimBegin, claimCommit, applyCommit, shutdownPhase`를 기록한다.

전송만으로 수락을 추정하지 않으며 라우터와 서버 어느 쪽에도 기록이 없는 누락은 실패로 분류한다.

결제 식별자는 `checkout_id → payment_attempt.attempt_id → payment_recovery_job.payment_attempt_id`로 잇는다. 원본과 재시도, 서버가 쓴 응답과 구매자가 끝까지 받은 본문을 구별한다. 구 노드의 요청 ID가 없으면 시험용 순번과 서버 진입 로그를 맞춘다.

PAID는 단일 판매자 기준으로 확인한다. `CAPTURED` 1건, 대역 고유 capture 효과 1건과 `purchase_order` PAID가 전제다. 저장 금액 및 통화가 일치해야 한다. `settlement_journal`에서 같은 checkout이고 `source_refund_id IS NULL AND source_order_id IS NULL`인 매입 분개는 1건이다. `settlement_entry`의 차변 합과 대변 합은 서로 같아야 하고 기대 금액과도 같아야 한다. 0원 양변은 실패다.

합성 재고의 가용+예약+확정 수량은 시작 수량과 같아야 한다. 음수와 주문 수량 초과 확정은 0건이다. 원격 재고 셀은 workflow와 location의 CLAIMED 및 실제 예약 ID를 추가 대조한다. 로컬 재고 셀만으로 원격 인계를 주장하지 않는다. 고객 미응답, 외부 효과 발생 뒤 비결제 상태 등 역방향 누락도 **전체 제출 키에서 출발**해 찾는다.

## 6. 측정 계획과 판정식

### 동일 조건

**P 추정.** 각 셀에서 동일한 데이터를 초기화한다. A/B1은 AB, BA, AB 순서로 최소 3쌍을 실행한다. B2는 B1의 결함을 고정한 뒤 B1/B2 별도 3쌍으로 비교한다. seed 1337과 단일 판매자 및 승인 50ms, 매입 80ms 지연은 대역 **입력값**이다. 정한 장벽 도달 뒤에만 종료하며 sleep으로 순서를 추정하지 않는다. 요청 키, 결제 상태, FX, 데이터, 서비스 수와 JVM 설정을 짝마다 고정한다. 작은 표본은 개별 시간과 최댓값을 공개하며 결제 p99 개선 주장은 하지 않는다.

**L 추정.** 로컬 JDK 25, 동일 앱 2대(각 2 vCPU와 1GiB), 주 PostgreSQL 18.6 1대, 주 풀 10개씩을 기준으로 한다. 전용 검색 풀과 원격 예약 및 결제 호출은 비활성이다. 한 판매자, 구매자별 고유 수량 1개, 본 측정 재고 1,000개로 설정하며 웜업 30초는 제외한다.

`PUT /api/buyers/{buyerRef}/cart/items/{sellerId}/{skuId}`로 장바구니를 준비한다. 제출은 `POST /api/buyers/{buyerRef}/cart/checkout`까지만이고 `GET /api/checkouts/{id}`로 첫 RESERVED를 확인한다.

결제 대역 서버가 없고 `/payment`나 승인 복귀도 호출하지 않는다. 회원별 다른 입력과 공통 서명 키를 쓰며 checkout의 `Idempotency-Key`는 같은 업무를 재전송할 때만 재사용한다.

**L 표본.** 2세션/s × 180초 = 신규 checkout 360개, VU 8개 고정이다. 세션, 조회, 재시도를 구별하고 같은 seed와 시퀀스를 재생한다. 재합류 검증 전에 두 번째 제외를 강행하지 않는다. 정상 요청, 기존 연결, 실패, 10초 음성 대조를 구분해 3쌍 이상 반복한다.

JVM GC와 CPU 및 DB 획득 대기를 수집한다. 라우터 큐, 실제 가용 노드 수, 외부 실험 여부도 기록한다. 주입 장벽을 놓치거나 처리 0건, 상관관계 유실, 자원 또는 seed나 기준 코드 차이, 다른 실험 중첩은 무효 조건이다. 교체 실패와 응답 손실, 수렴 지연은 무효가 아니라 실패로 보고한다. 실제 배포와 같지 않은 로컬 라우터 및 자식 JVM 관측의 한계를 명시한다.

### 마감과 대사

**요청 판정.** `client_loss = 수락 확인 후 본문 끝 미수신 / 서버 수락 요청`이며 5xx는 응답 유실과 구별한다. `completion = 기준 상태와 모든 불변식을 만족한 고유 업무 / 제안한 고유 업무`다. 미시작, HTTP 오류, 202, 분류된 미결, 중복 입력은 각각 센다. 구간별 p50/p95/p99 분모와 요청 수, 모든 짝의 차이를 보관한다.

**회복 시각.** `t_restore`는 장애 해제 신호가 실제로 적용된 시각이다. [기존 계산](../../load-tests/chaos/slo.py)처럼 3초 간격 canary가 두 번 연속 성공하면 **첫 성공 시각**에서 `t_restore`를 뺀다. 두 번째 성공 확인 시각도 남긴다. P는 별도 요청 쌍으로 결제 프로토콜 재개만, L은 비결제 예약을 확인한다. P에는 반복 부하를 생성하지 않는다. 연속 성공이 없으면 0초가 아니라 미관측 실패다.

**추정 마감.** 일회성 장애 셀의 고정 관찰 창은 해제 뒤 `30 + 60 + 41 + 2 + 2×1 + 15 + 10 = 160초`다. 신규 가용 지연, 복구 lease, 호출 점유, 최초 poll, 두 poll, 초기 재예약 여유, 관측 여유 순이다. 병렬 구간도 더한 **실험 종료선**이므로 시스템 수렴 보장을 뜻하지 않는다. 장기 backoff 셀은 15초를 900초로 바꿔 1,045초로 사전 구분한다. 창을 넘긴 미결은 상태와 다음 가용 시각을 적고 수렴 실패로 남긴다.

시험 종료 시 `PAID 일치 / 정상 취소·실패 / 구매자 대기 / 운영 검토 / 자동 재시도 대기 / 미분류`의 합이 고유 키 수와 일치해야 한다. 각 셀이 의도한 대기 및 검토 상태만 허용한다. 실제 24시간 경계는 별도 재시도 예산 회귀 시험에만 근거로 쓴다.

### 기존 회귀 명령: 후속 실행

워크트리 루트에서 실행한다. JDK 25와 Docker, 실제 결제사 환경 변수 미상속, 고유 시험 DB가 전제다. 아래 명령 중 Docker가 필요한 명령은 실제 소유 guard가 통과한 뒤 실행한다. 계획 작성 시점에 미실행이며 후속 결과는 EXP-222에 분리한다.

```sh
git rev-parse HEAD
java -version
docker version
./gradlew :Atlas-application:bootJar
./gradlew :Atlas-application:test --tests '*PlatformConfigurationTest' --tests '*SchedulingConfigurationTest' --tests '*PaymentRecoverySchedulerTest'
./gradlew :Atlas-application:test --tests '*PaymentRecoveryIntegrationTest' --tests '*PaymentRecoveryRetryBudgetIntegrationTest' --tests '*PaymentWorkflowCrashWindowIntegrationTest'
./gradlew :Atlas-application:test --tests '*CheckoutCaptureFencePostgresIntegrationTest' --tests '*PaymentApprovalAbandonmentIntegrationTest' --tests '*RemoteReservationCheckoutIntegrationTest'
```

### 신규 통합 시험과 비결제 부하 구현 후

신규 JUnit 실행기는 환경 변수 `DRAIN_*`를 읽어 P를 실행한다. 긴 프로세스 셀을 기본 CI에서 분리한다. 선택 실행에서 0건 또는 전부 skip은 실패다.

L 하네스는 기준 SHA를 `git archive`로 격리 빌드하고 공통 시험 계측만 적용한다. 현재 작업 트리와 운영 소스 및 빌드 설정이 일치하는 전체 SHA를 `MATCHING_BASELINE_SHA`에 지정한다. 최초 계획 SHA는 API 변경 뒤 L 기준선으로 재사용하지 않는다. 앱의 Git 브랜치는 바꾸지 않는다.

```sh
export ATLAS_MEASURE_LOCK="$(git rev-parse --path-format=absolute --git-common-dir)/../.omp/scripts/measure-lock.sh"
test -x "$ATLAS_MEASURE_LOCK" || exit 1
export ATLAS_LOCAL="$PWD/.local"
export DRAIN_OUT="$ATLAS_LOCAL/out/issue-1337/$(date -u +%Y%m%dT%H%M%SZ)"
export DRAIN_SEED=1337 DRAIN_PAIRS=3 DRAIN_ARMS=A,B1
bash load-tests/rolling-drain/run.sh --mode protocol --out "$DRAIN_OUT"
./gradlew clean check
: "${MATCHING_BASELINE_SHA:?예약 부하 기준 커밋의 전체 SHA 지정}"
bash load-tests/rolling-drain/run.sh --base "$MATCHING_BASELINE_SHA" --mode reservation-only --pairs 3 --seed 1337 --rate 2 --duration 180 --grace 45 --out "$DRAIN_OUT/L"
python3 -B load-tests/rolling-drain/judge.py --input "$DRAIN_OUT" --canary-seconds 60 --grace-seconds 45
```

P와 L이 같은 호스트의 공유 잠금을 서로 다른 실행 태그로 순차 획득한다. P는 Testcontainers 기동 전에 소유자를 검사한다. acquire와 release에만 `ATLAS_MEASURE_NO_DOCKER=1`을 붙여 호스트 전체 볼륨 정리를 막는다.

`docker ps` 성공과 동일 Docker 컨텍스트를 확인한다. `env -u ATLAS_MEASURE_NO_DOCKER "$ATLAS_MEASURE_LOCK" guard "$TAG"`로 실제 소유 라벨을 검사한다. 다른 실행이 있거나 소유자가 불명이거나 잠금이 없으면 중단한다. 주기적 heartbeat와 종료 때 태그 확인을 유지하며 전역 prune을 하지 않는다. `./gradlew clean check`도 Docker를 쓰므로 위 실행기와 별도로 소유권을 확인한다.

## 7. 관측, 중단, 복구 및 의존성

### 지표와 이벤트

[대시보드](../../grafana/dashboards/atlas-reliability.json)에서 `atlas.payment.recovery.stage.jobs`와 `atlas.payment.recovery.stage.oldest_due_age_seconds`를 함께 본다. `atlas.payment.recovery.poll.failures`, `atlas.payment.recovery.duration`, `atlas.queue.claim.duration{queue="payment_recovery_job"}`도 같은 시간축으로 비교한다. 공유 DB gauge는 노드 합이 아닌 max, counter는 프로세스 재기동 전후 증가량을 쓴다. lease와 수락의 정확한 시점은 gauge가 아닌 이벤트와 커밋 증거로 판정한다.

로그는 `run/cell/node/phase/requestId/checkoutHash/attemptHash/jobHash/leaseFingerprint`와 단조 경과 시간 및 DB 시각을 묶는다. 원문 승인 토큰과 URL 쿼리 및 인증키, 구매자 정보는 저장하지 않는다. 메트릭 차원은 `arm, phase, stage, result` 등 유한 집합으로 제한한다.

### 중단과 재합류

확인 뒤 신규 점유나 수락이 생기거나 수락 응답을 잃으면 정상 교체 실패다. 재합류 실패와 강제 종료, 중복 효과, 재고 또는 원장 불일치도 다음 대상 제외를 중단할 조건이다. 증거를 남기기 위해 정상 생존 노드의 상태 확인과 인계 관찰은 계속한다.

1. 정상 서버에 신규 유입 고정, 교체 중 서버로 향하는 신규 요청 차단
2. 기존 checkout과 provider 효과 대조 후 lease 만료 및 복구 확인
3. 상태 또는 금액이 불명이면 기존 운영 검토 절차로 격리
4. 이전 검증 빌드로 새 프로세스 기동
5. readiness와 정상 업무 canary를 모두 확인한 뒤 단계별 재합류

종료한 JVM의 임의 재개, 강제 lease 삭제, 같은 거래의 새 결제 생성, 원장 수동 보정은 하지 않는다.

### 이슈 간 의존성

- #1336 DB 예산: 실험 유효성 통제 조건, 코드 선행 관계 0건
- #1334: `SchedulingConfiguration`과 복구 주기 공유, 청구 지연 실험과 동시 실행 금지
- #1342: 적용 전후 승인 점유 계약의 기준 SHA와 실험 조건 분리
- #1344: 새 FX 시각 고정
- `f0b2da1e`: 별도 로컬 작업, 합류 뒤 복구 및 상태 전이 대조

### 완료 조건

- [ ] P0~P9와 L0~L3의 입력 및 실제 장벽, 응답, 외부 효과, 업무 적용 원장 확보
- [ ] 기존 시험과 달라진 검증 범위 설명
- [ ] P3b의 건별 검사 없는 변이에서 둘째 점유 포착, B2에서 같은 둘째 일감의 생존 노드 인계 입증
- [ ] 최초와 마지막 수락 및 점유를 기록하고 TERM부터 종료까지 경과 공개
- [ ] 대체 노드 경로 확인, canary 및 기존 미결 해소 시간 분리
- [ ] 단일 노드 대조와 반복 실패 및 무효 사유, 비결제 부하와 **미검증인 결제 포함 실부하**의 결과 구분
- [ ] 의도한 끊김과 의도하지 않은 유실의 분리 집계
- [ ] `$ATLAS_LOCAL/out/issue-1337/`에 JUnit XML, 판정 JSON, 원자료 및 그래프와 설정 해시 보관
- [ ] [증거 기준](../00-governance/change-evidence-standard.md)에 따라 신규 EXP와 선택 근거 ADR 번호를 통합 직전 확인
- [ ] `docs/operations-guide.md`에 중단과 재합류, 2초/30초 차이 기록
- [ ] 신규 EXP의 `docs/03-experiments/traffic-audit-2026-12.jsonl` 행 및 `python3 load-tests/generate-traffic-inventory.py` 결과 관리
- [ ] [PR 양식](../../.github/PULL_REQUEST_TEMPLATE.md)의 검증, 한계, 복구 근거 연결

### 구현 후 변경 근거

- 제어: 공유 잠금 확인, Docker 소유권 검사, JUnit 실행 수 확인을 포함한 `run.sh --mode protocol`
- 자식 JVM: 다른 통합 시험의 `@Configuration` 혼입 방지를 위한 `main` 클래스 경로 및 `PaymentDrainNode` 사용
- P3b: private `process` 변경 없이 첫 처리 반환 후 다음 `claimNextDue` 직전에 장벽 배치, 트랜잭션 종료 확인
- B2: 변이와 건별 진입 차단은 시험 전용, B1 관측과 운영 신호 경로 확인 전 기본 동작 변경 보류
- L: 활성 프로세서 2개 및 힙 512MiB 지정, 전용 CPU 및 메모리 격리 없는 정합성 시험
- 통합: #1334 첫 poll과 최초 가용 시각 설명, #1336 풀, #1342 결제 대역, #1344 환율 시각 대조

## 8. RDD 기록

**이력서 한 줄 초안(실측 전):** 서버 교체 중 결제 응답 유실과 복구 공백을 줄이기 위해 유예 연장과 수신 제외, 건별 점유 중단을 비교한다. 추정 목표는 정상 종료 45초 이내와 응답 유실 및 중복 금전 효과 0건이다. 실제 프로세스 인계와 업무별 대사로 검증한다.

1. 원장이 맞고 프로세스가 종료돼도 고객 요청이 안전하다고 단정하지 않는 이유
2. 수신 제외만으로 충분한 조건과 배치 안에서 각 점유까지 막아야 할 조건의 구분
3. 매입 직후 응답 유실과 대체 노드 준비 실패가 겹쳤을 때 거래 확인과 복구 순서
