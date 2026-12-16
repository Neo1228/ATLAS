# #1337 순차 재배포 중 결제 요청과 복구 작업의 인계 검증

- 상태: 시험 도구 구현 · [EXP-222 검증 기록](../03-experiments/EXP-222-payment-drain-handoff.md) · [이슈 #1337](https://github.com/Neo1228/ATLAS/issues/1337) · Refs #1337
- 기준: `main@5d9d63ac27686c341274003c651ff2b2214ff9a0`. 최초 계획 시점의 수치이며 실행 결과는 EXP-222에 별도 기록한다. 아래의 기본 설정·과거 근거·산식 외 신규 표본·시점·자원·목표 수치는 모두 **추정**이다.
- 첫 착수점: 두 JVM이 같은 복구 일감을 볼 때 A가 첫 건을 선점한 직후 멈춘다. 수신과 신규 선점 중단을 확인한 후 첫 건을 풀어 주고, A가 같은 `poll()` 반복문에서 둘째 건을 새로 가져가는지 기록한다. 요청 차단만으로는 검증되지 않는 경계다.

## 1. 해결할 문제와 판정

**서버를 한 대씩 교체할 때 이미 받은 결제의 응답이 사라지거나 진행 중인 복구 작업이 다음 서버에 제때 넘어가지 않을 수 있다.**

고객이 성공 응답을 받았는지, 실제 승인·매입이 몇 번 반영됐는지, 주문·재고·원장이 언제 일치했는지를 서로 다른 결과로 남긴다. 뒤늦게 결제가 맞아도 응답을 잃은 건은 실패다. 반대로 요청 재전송 횟수가 곧 중복 청구 횟수는 아니다.

| 구분 | 통과선(추정 목표) |
|---|---|
| 정상 교체 | 대상 제외 확인 뒤 구 노드 신규 업무 수락 0, 선점 중지 확인 뒤 신규 선점 0, TERM부터 프로세스 종료까지 45초 이내, 비의도 강제 종료·수락한 요청 응답 유실 0 |
| 잘못된 재합류 | readiness 또는 실제 요청 경로 중 하나라도 실패하면 다음 교체 0회, 정상 노드 유지 |
| 끊김·강제 종료 대조 | 의도한 응답 유실을 별도로 확인. 중복 금전 효과·재고 초과·원장 불일치·미분류 0건. 장애 해제부터 새 canary의 연속 성공까지 60초 이내를 탐색 목표로 삼음 |
| 해석 | 같은 업무의 기존 미결 해소 시간은 별도 측정. 60초 lease가 있기에 새 canary 성공을 모든 미결의 복구로 간주하지 않음 |

**Non-goals:** 운영 재배포, 실제 결제·Sandbox·환율 호출, 복구 상한 임의 단축, 자동 환불·수동 원장 수정, 전체 스케줄러 재설계, #1342의 승인 중복 호출 자체 최적화, 비공개 배포 도구 도입. 실운영 무중단 보장은 이 실험의 결론이 아니다.

## 2. 사실·가정·미결

### Fact: 설정과 실행 경로

| 확인한 경계 | 코드·문서와 의미 |
|---|---|
| 종료 시간 | [application.yml](../../Atlas-application/src/main/resources/application.yml) 5, 31–34행은 graceful과 **단계별** 30초다. [SchedulingConfiguration](../../Atlas-application/src/main/java/com/atlas/application/config/SchedulingConfiguration.java)의 `paymentRecoveryTaskScheduler`는 스레드 1개, `waitForInFlightTasks`는 종료 시 진행 작업 대기와 풀별 10초를 지정한다. [compose.yaml](../../compose.yaml) 95–96행은 application 유예 45초다. `30+10=40`을 전체 종료 보장으로 간주할 수 없다. |
| 수신 | [관측 프로필](../../Atlas-application/src/main/resources/application-observability.yml)은 관리 포트 8081, 기본 loopback, readiness는 `readinessState,db`다. 비즈니스 요청의 실제 라우팅과 선점 중지를 보장하지 않는다. [ADR-0189](../02-decisions/adr/ADR-0189-scale-out-lifecycle-and-lease-durability.md), [ADR-0191](../02-decisions/adr/ADR-0191-platform-config-recovery-and-observability.md), [EXP-210](../03-experiments/EXP-210-scale-out-durability-verification.md)도 설정과 실측을 구분한다. |
| 결제 입구 | [BuyerCheckoutController](../../Atlas-application/src/main/java/com/atlas/application/controller/order/BuyerCheckoutController.java)에서 `POST /api/checkouts/{id}/payment`는 checkout ID로 진입한다. `GET .../payment/return?token=...`은 상태 변화가 있는 승인 복귀이고 **조회용 GET이 아니다**. 상태 확인은 `GET /api/checkouts/{id}`, 필요 시 `POST .../reconcile`에 `Idempotency-Key`를 붙인다. |
| 결제와 주문 적용 | [CheckoutPaymentServiceImpl](../../Atlas-order/src/main/java/com/atlas/order/service/impl/CheckoutPaymentServiceImpl.java) 222–310, 533행 이후의 `completeApproval → reconcile → claimBeforeCapture → applyPaymentResult`를 추적한다. 원격 예약에서는 claim 불명 시 매입을 앞당기지 않는다. [PaymentServiceImpl](../../Atlas-payment/src/main/java/com/atlas/payment/service/impl/PaymentServiceImpl.java) 66–110, 157–218행의 호출 선점 기한 산식은 기본 `(2+10)×3+5 = 41초`다. **모든 승인 복귀가 이 선점을 획득하는 것은 아니다.** 실제 `provider_call_claim_until`을 기록한다. |
| 복구 주기 | [PaymentRecoveryScheduler](../../Atlas-application/src/main/java/com/atlas/application/service/PaymentRecoveryScheduler.java) 163–228행의 `poll`은 기동 후 최초 2초, 이후 fixed delay 1초다. `expireExhausted → resumeExpiredApprovalWaits → claimNextDue(1, ...) → process`를 실행하며 한 배치 최대 10개를 한 건씩 가져온다. **30초는 신규 일감의 초기 가용 지연**으로 첫 poll과 다르다. |
| 인계 | [PaymentRecoveryRepository](../../Atlas-payment/src/main/java/com/atlas/payment/repository/PaymentRecoveryRepository.java) 159–224, 250–276, 505–538행. `PENDING`, `available_at ≤ CURRENT_TIMESTAMP`, `lease_until` 없음 또는 만료인 행을 `FOR UPDATE SKIP LOCKED`로 선점한다. 이전 토큰이 남은 재선점은 `abandoned_claim_count`를 증가시킨다. `complete`는 이미 APPLY·COMPLETED인 경우도 참일 수 있어 반환값만으로 소유권을 증명할 수 없다. |
| 장기 실패 | [ADR-0038](../02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md), [ADR-0106](../02-decisions/adr/ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md), [운영 가이드](../operations-guide.md)의 결제·환불 복구 기준. 기본 lease 60초, backoff 1초~15분, 재시도 24시간·총 선점 202회·버려진 선점 8회. `WAITING_FOR_BUYER`는 승인 전 자동 재요청 금지다. |
| 금전 기준 | [FR-017·BR-017·INV-014 및 FR-037](../01-requirements/requirements-index.md): 고정한 환율과 금액·통화가 일치하는 확정 결과만 반영한다. 응답 불명 시 조회가 먼저이며 재시도가 새 금전 효과를 만들면 안 된다. |
| 과거 하네스 | [EXP-146](../03-experiments/EXP-146-two-instance-chaos-slo-matrix.md)은 두 노드 직행·재기동, 시나리오 1회, 수신 제외 미재현이다. [stack.sh](../../load-tests/chaos/stack.sh) 17–18행은 이미 `exit 2`다. 그 아래 약 10초 후 강제 종료 및 일반 health 재기동 코드는 **과거 비교 설명**이고 지금 실행되는 기준선이 아니다. |

### Assumption: 증상에서 반증까지

| 가정 | 근거 → 구분 실험 → 기각 조건 |
|---|---|
| H1. 기존 연결 재사용이 수신 제외를 뒤늦게 반영한다. | 신규 연결과 같은 keep-alive 연결을 모두 보내고, 제외 확인 뒤 구 노드에 도착한 업무 요청을 센다. 두 경우 모두 0이며 손실이 다른 구간에서 생기면 기각한다. |
| H2. 시작된 poll 내부에서 추가 선점이 생긴다. | 첫 건 처리 중 제외 → 둘째 건을 due로 만든 뒤 진행한다. 구 노드의 선점 커밋이 중단 확인 이후에도 있다면 가설 지지, 모두 새 노드가 처리하면 해당 조건에서는 기각한다. |
| H3. 외부 효과 후 응답 유실과 적용 전 종료는 서로 다른 복구 경로다. | 모의 매입 직후 응답을 잃은 셀과 `CAPTURED` 저장 뒤 주문 적용 전 중지한 셀을 분리한다. 전자는 상태 대조, 후자는 새 매입 없이 적용만 필요하다. |
| H4. 한 대에 남는 부하가 원인이지 인계가 원인이 아닐 수 있다. | 교체 없이 한 대만 가동한 대조에서 같은 지연·오류가 나면 부하 부족으로 먼저 분류한다. 풀·도착률을 군별로 임의 조절하지 않는다. |

### Open question과 실행 경계

- [REAL_PROVIDER](../../load-tests/REAL_PROVIDER.md)는 결제 대역을 **단위·통합 계약 시험에만 허용**하고 기존 결제 부하·장애 하네스를 중단했다. 따라서 아래 P는 한정된 JUnit 프로토콜·수명주기 통합 시험, L은 **결제 진입 이전**의 비결제 로컬 부하다. 같은 결제 대역으로 대량 부하를 내는 우회 스크립트를 만들지 않는다. 결제 포함 실부하 p99는 별도 정책 및 실행 범위 승인 전 미검증으로 남긴다.
- 실제 운영 분산기의 제외 전파·연결 처리 시간과 종료 코드 정책은 미상이다. 여기서는 테스트 라우터의 제외 확인 시각과 구 JVM의 실제 마지막 수락을 같이 기록한다. JVM의 SIGTERM 종료 코드 하나로 정상 정리를 판정하지 않는다.
- 운영 측 선점 중지 신호 전달 방식은 아직 결정하지 않는다. 우선 시험 전용 명령으로 구분하고, 수신 제외만으로 충분하면 새 관리 API나 영속 상태를 도입하지 않는다.

## 3. 제안과 대안

| 군 | 절차와 대조 의미 |
|---|---|
| A 기준선 | 같은 두 앱·라우터·데이터·시간 제한에서 별도 제외 없이 TERM. 45초 감시와 요청·작업별 결산은 B와 동일하다. |
| B1 최소안 | 분산기에서 대상 제외 → 실제 제외 확인 → TERM. 선점은 기존 수명주기만 사용한다. B1이 모든 경계를 만족하면 여기서 끝낸다. |
| B2 조건부 | B1에서 새 선점이 재현될 때만 노드별 수신 제외와 신규 선점 중단을 모두 확인한 뒤 TERM. 기존 요청과 이미 선점한 작업의 종료·영속 인계는 허용한다. |
| 대안 | 유예 연장만으로는 마지막 신규 유입을 막지 못한다. 일괄 재시도는 이미 매입한 결제를 구별하지 못한다. 전용 중앙 락·새 큐는 기존 DB 임대와 중복이고 실패 지점도 추가하므로 우선 기각한다. |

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

- A는 별도 중단 확인을 만들지 않으므로 TERM 이후의 수신·선점을 기준선으로 센다. B1은 수신 제외 뒤 TERM을 기준으로 신규 선점을 기록하되 사전 중단 증명이 필요한 경우 B2로 넘어간다. B1·B2의 `t_exclude_ack`는 설정 요청 시각이 아니라 라우터 세대가 실제로 바뀌고 이전 세대의 배정 중 구간을 모두 통과한 시점이다. 진행 중 응답은 계속 반환한다. `t_request_stop`은 제외 확인과 이미 배정된 요청의 서버 진입 확인 중 늦은 값이다. 두 시점 사이의 늦은 도착도 별도로 센다. 제외 확인 뒤 **새로 배정한** 건은 한 건만 있어도 실패다.
- `t_claim_stop`은 단순한 플래그 설정이 아니다. 이미 시작한 선점 트랜잭션이 커밋·롤백된 뒤 신규 선점 진입이 불가능하다는 확인이다. 구 노드의 이 시점 이후 선점과 다른 정상 노드가 가져간 일감을 구별한다. `t_term`과 `t_exit`은 부모 프로세스의 단조 시계로 기록한다. 제외부터 종료까지의 전체 시간도 별도 공개한다.

## 4. 후속 수정 위치와 구현 순서

경로는 저장소 루트 기준. `T` = `Atlas-application/src/test/java/com/atlas`, `A` = `Atlas-application/src/main/java/com/atlas/application`. 아래 신규 파일은 후속 구현 대상이며 아직 없다.

1. **단일 프로세스 기준 고정.** [PaymentWorkflowCrashWindowIntegrationTest](../../Atlas-application/src/test/java/com/atlas/payment/PaymentWorkflowCrashWindowIntegrationTest.java)의 `intentCommittedBeforeProviderDispatchIsRetriedByTheDurableJob`, `persistedCaptureWithoutOwnerApplicationIsAppliedOnceByTheRecoveryWorker`, [PaymentRecoveryIntegrationTest](../../Atlas-application/src/test/java/com/atlas/payment/PaymentRecoveryIntegrationTest.java)의 기존 선점·늦은 결과 회귀를 먼저 실행한다. 기존 단위 시험을 중복하지 말고 교체·노드 경합·고객 응답 추적만 추가한다.
2. **P: 실제 프로세스 수명주기 통합 시험.** `T/payment/PaymentDrainProcessIntegrationTest.java`·`PaymentDrainNode.java`(신규, 같은 패키지)에서 부모 JUnit이 별도 JVM 두 개를 `ProcessBuilder`로 시작한다. `Atlas-application/build.gradle`의 test 작업에 `atlas.drain.classpath = sourceSets.test.runtimeClasspath.asPath` 및 main 설정 디렉터리의 절대 경로를 시험 전용으로 전달한다. 자식은 [AtlasApplication](../../Atlas-application/src/main/java/com/atlas/AtlasApplication.java)을 기동하고 `spring.config.location`으로 main 설정 디렉터리를 지정해 테스트용 YAML이 운영 기본값을 가리지 않게 한다. `observability` 프로필, 서로 다른 업무·관리 포트, 공통 테스트 JWT 키, 동일 Testcontainers PostgreSQL, 서로 다른 노드 ID를 사용한다. 포트·가용성·기동 실효값 확인 전에는 측정하지 않는다.
3. **경계별 입력을 통제한다.** 신규 `T/payment/DrainScenarioDispatcher.java`는 [PayPalIntegrationTestSupport](../../Atlas-application/src/test/java/com/atlas/payment/PayPalIntegrationTestSupport.java) 451–465행의 loopback·FX 시험 구성과 동일한 로컬 계약을 사용한다. 부모에서만 대역을 소유하고 두 JVM에 같은 주소를 전달한다. 자식별 정적 맵은 공유되지 않는다. 요청 ID별 `GET/authorize/capture/void` 수, 고유 효과 ID, 단가·통화, 응답 송신 확인을 분리한다. 실제 키·외부 주소를 상속하지 않고 localhost 이외 목적지는 시험 시작 전에 거부한다. #1342의 `ApprovalScenarioDispatcher`가 통합됐다면 동일 계약을 확인해 중복 대역을 만들지 않는다.
4. **라우팅과 관찰.** 신규 `T/payment/DrainTestRouter.java`에서 테스트 전용 loopback HTTP 라우터와 재사용 가능한 두 upstream 클라이언트를 둔다. 요청별로 활성 노드 세대를 다시 읽고, 헤더·본문을 그대로 넘기되 자동 재시도·리다이렉트·캐시는 끈다. 제외된 노드의 진행 요청을 강제로 닫지 않는다. 동일 클라이언트 연결 및 새 연결을 따로 표기한다. [RequestCorrelationFilter](../../Atlas-application/src/main/java/com/atlas/application/filter/RequestCorrelationFilter.java)가 새로 발급한 `X-Request-ID`와 시험 요청 순번을 연결한다. 응답 유실 때는 서버 진입 시점의 시험용 상관 로그로 보완한다. 자식 제어는 부모 소유 로컬 파이프만 사용하고 외부 제어 API는 만들지 않는다.
5. **처음에는 동작을 바꾸지 않는다.** 시험 전용 리스너가 준비 상태 변화, 종료 시작·완료, 각 pool 마감, `PaymentRecoveryService.claimNextDue` 반환, `process` 종료를 기록한다. 선점·적용의 실제 커밋 여부는 별도 읽기 연결에서 확인한다. 시험 장벽은 트랜잭션 밖에 두며 이미 보유한 잠금 때문에 다른 서버가 진전하지 못하는 인공 경합을 만들지 않는다. 경합 시험에서만 잠금 대기를 별도 주입한다.
6. **B2가 필요한 증거가 생긴 뒤에만** `A/service/PaymentRecoveryScheduler.java`의 `poll` 진입과 **각 claim 직전**에 수명주기 검사를 둔다. 신규 `A/service/PaymentRecoveryDrain.java`는 `RUNNING → QUIESCING → DRAINED`와 선점 진입 수를 인스턴스 범위로 유지한다. 시작한 선점 구간 수를 같은 임계 구역에서 증가시키고 커밋·실패 후 finally로 감소시킨다. 외부 요청·`process` 전체를 잠그지 않는다. 새 진입이 닫히고 시작한 선점이 0이 된 시점에만 확인 신호를 낸다. 처리 중인 일감은 원래 토큰으로 완료하거나 기존 기한에 따라 회수된다. 앱 전체 공용 락·DB 행 강제 해제 금지다.
7. **실제 적용 범위 분기.** 시험에서는 부모가 제어 파이프로 B2를 호출한다. 실제 운영 신호가 없다면 먼저 `ContextClosedEvent` 기반 차단을 비교하되 이는 **TERM 이후**여서 사전 확인과 동등하지 않다. TERM 이전 확인이 필요하다는 결론이면 내부 제어 경로의 인증·접근 범위·유예 예산 결정 전 배포 가능으로 판정하지 않는다. 기존 `A/config/SchedulingConfiguration.java`, `application.yml`, `application-observability.yml`, `compose.yaml`은 A/B에서 고정한다. 계측으로 부족한 단계가 밝혀지기 전 설정 상한·외부 API·DB 스키마·마이그레이션 변경은 없다.
8. **L: 비결제 교체 부하.** 신규 `load-tests/rolling-drain/{run.sh,compose.yaml,router.py,traffic.js,observe.py,judge.py}`를 둔다. [기존 matrix](../../load-tests/chaos/matrix.py)의 시간창, [checkout.js](../../load-tests/chaos/checkout.js)의 구매자별 장바구니 분리, [audit.py](../../load-tests/chaos/audit.py)의 재고 대조, [slo.py](../../load-tests/chaos/slo.py)의 연속 성공 계산만 이식한다. `stack.sh`의 중단을 해제하거나 누락된 대역 파일을 복구하지 않는다. 기존 harness의 폐기된 결제 분기와 섞지 않는다. 두 군에 동일한 라우터를 쓰고 P와 L의 측정값도 합치지 않는다.

## 5. 입력·장애·기대 결과

### P 통합 시험: 한 셀에 한 실패 지점

각 셀은 독립된 구매자·장바구니·checkout과 재고를 준비한다. 합성 단일 판매자 SKU 1개, 수량 1, 정가 10,000원(추정 입력), 고정 FX 응답을 쓴다. [결제 통화 기준](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md)에 따라 저장한 USD 금액을 대조하며 실환율로 재계산하지 않는다. 운영 주문을 복사하지 않는다.

| 셀 | 순서·주입 | 기대 결과와 invariant | 핵심 증거 |
|---|---|---|---|
| P0 정상 | 장바구니 checkout → RESERVED → 결제 제출 → 승인 복귀 → 응답 완료 중 교체 | 생존 서버 조회 PAID. 매입·정산 각각 한 번. 고객 응답과 적용 일치 | 요청 수락/본문 완료/checkout·attempt·journal |
| P1 승인 응답 지연 | 대역이 승인 효과를 기록한 뒤 2초 지연 → 교체 → 응답 반환. 별도 셀은 기본 읽기 한도 10초보다 긴 12초 지연 | 전자는 정상 배출, 후자는 UNKNOWN 등 실제 상태를 기록한 뒤 같은 결제 조회로 확정. 승인·매입 요청 수와 효과 수 별도 | 승인 ID·상태 조회·중복 호출·처리 시간 |
| P2 매입 응답 유실 | 매입 효과 기록 → 응답 연결 단절 → 구 노드 종료 → 생존 노드에서 상태 확인 | 화면 실패는 실패로 남기고 매입 결과 확인 전 새 금전 작업 금지. 동일 매입 ID와 원장 1건으로 수렴 | 대역 수신·효과·클라이언트 단절·job 단계 |
| P3 선점 직후 | due 1건을 구 노드가 커밋한 뒤 장벽 → 새 일감 1건을 due로 전환 → 제외·중지 → 장벽 해제. P3a는 생존 노드 선점을 허용, P3b는 아래 양성 대조 포함 | 첫 건은 완료 또는 영속 인계. 두 번째를 구 노드가 새로 선점하지 않음. 생존 노드가 먼저 가져간 P3a만으로 배치 내부 보호를 입증하지 않음 | 선점 커밋 순서, 노드·토큰 지문·배치 ID·인덱스, 중단 확인 |
| P4 임대 만료·역전 | 선점 직후 자식만 종료하거나 정지 → 만료 직전/동일/직후 재선점 → 구 소유자 늦은 완료·재예약 전달 | 만료 전 탈취 0, 만료 뒤 새 토큰 한 개. 이전 소유자가 새 결과를 덮지 않음. 이미 끝난 APPLY의 true 반환은 별도 분류 | DB 시각, 기존/신규 토큰 지문, abandoned 증가량, 실제 갱신 행 |
| P5 적용 전후 | 외부 매입과 `CAPTURED`·`APPLY/PENDING` 저장 후 주문 반영 전 중단. 별도 셀은 반영 트랜잭션 중 rollback | 재매입 없이 새 서버가 주문·재고·원장 적용. 중간 rollback으로 반쪽 반영 0건 | 전후 snapshot·journal 잔액·재고 보존 |
| P6 중복·재시도 | 승인 복귀 2개를 양쪽에 동시에 전달 → 동일 callback 재도착 → 상태 조회 및 필요한 경우 동일 키 reconcile | 늦은 응답이 PAID를 이전 상태로 돌리지 않음. 중복 승인 **요청**은 #1342로 분리. 효과와 매입은 중복 0 | HTTP 순서·서버 로그·금전 ID별 횟수 |
| P7 대기·만료 | 구매자 승인 전 WAITING_FOR_BUYER → 일시 중지 → `approval_expires_at` −1µs/정각/+1µs를 별도 시계 시험으로 재현 | 승인 대기 중 자동 승인 시도 0. 기한 도달 뒤 상태 확인, 미승인 종료와 이미 확정된 결제를 구분 | sweep 건수·provider GET·종결 상태 |
| P8 다중 장애 | 처리 결과 저장 실패 → lease 회수. 별도 셀에 버려진 선점 7회와 현재 만료 1건 주입 | 재시도 결과 기록과 버려진 선점을 분리. 8회 도달 시 NEEDS_REVIEW와 ABANDONED_CLAIMS, 임의 재큐 금지 | 오류 코드·attempt_count·abandoned_claim_count·소유자 |
| P9 대체 노드 불량 | 신규 JVM readiness 지연 또는 실제 API 오류 → 다음 노드 교체 시도 | 기존 정상 노드 유지, 다음 교체 금지. 교체 실패를 정상 완료로 집계하지 않음 | 관리 응답과 실제 경로, 라우팅 세대, 다음 TERM 수 |

**P3b 배치 내부 양성 대조:** 생존 노드 B의 HTTP와 readiness는 열어 두고, 첫 일감을 due로 만들기 전에 B의 `claimNextDue` 진입을 시험 장벽에서 막는다. 장벽 도달 신호를 확인한 뒤 구 노드 A가 배치 인덱스 0에서 첫 일감을 선점·커밋하게 한다. A의 첫 `process` 반환 직전(처리 트랜잭션 밖)에 두 번째 일감을 별도 트랜잭션으로 due로 커밋한다. 읽기 연결에서 PENDING·가용 시각·임대 없음·재시도/나이 조건을 확인하고 다른 선점자가 없음을 기록한다. B의 DB 트랜잭션이나 잠금은 잡지 않는다.

A의 수신 제외와 B2의 `t_claim_stop` 확인 뒤 첫 처리 반환 장벽을 열되 이 대조 셀에는 즉시 TERM을 보내지 않는다. 같은 `poll`의 인덱스 1까지 도달했거나 그 직전의 건별 중단 검사에서 종료했는지 시험 이벤트로 증명한다. A가 건별 검사에서 중단하고 두 번째 선점에 진입하지 않으면 B를 풀어 두 번째 일감의 B 선점·완료를 확인한다. 같은 데이터로 **배치 시작에서만 검사하는 시험 전용 변이**를 한 번 돌린다. 변이는 B2의 확인·라우팅은 그대로 두고 인덱스별 검사를 생략한다. 이때 A의 두 번째 선점 커밋을 판정기가 실패로 잡아야 한다. 변이가 잡히지 않으면 본 시험의 통과도 무효다. A의 검사 미도달, B 조기 진입 또는 관측 장벽 5초 초과(추정 시험 한도)는 무효로 분류하고 B 장벽은 finally에서 해제한다. 이 통제 셀의 지연을 실제 인계 시간·부하에 합산하지 않는다.

P4의 정확한 동률은 같은 격리 DB 트랜잭션에서 `CURRENT_TIMESTAMP`로 경계를 맞춘 repository 시험으로 분리한다. 실제 프로세스 시험에서는 시계 절삭으로 동률을 주장하지 않는다. P7·P8의 긴 기한도 시계/시험 행으로 조절하고 실제 24시간 관측으로 해석하지 않는다. P4·P8에서 강제 종료하는 대상은 부모가 기동하고 실행 ID와 PID를 일치시킨 자식에 한정한다.

### L 비결제 부하: 수신과 종료의 독립 검증

| 셀 | 입력·단계 | 기대·측정 |
|---|---|---|
| L0 단일 앱 대조 | 두 노드 중 한 대만 수신, 제안 도착률로 180초 | 교체 없이 오류·대기·drop이 이미 발생하면 하향 조정한 동일률로 A/B를 새로 시작한다. 실패한 원래 조건도 공개한다. |
| L1 정상·연결 재사용 | 새 연결과 기존 연결을 절반씩 유지. +45초에 A 제외 및 교체 → 대체 노드 확인 → +120초에 B 교체 | 제외 뒤 기존 연결로 온 신규 업무도 생존 노드로 전송한다. 건별 종료 시간·오류율·p99·완료율을 분리한다. |
| L2 부분 실패·되돌리기 | 교체 노드만 DB 준비 실패 또는 업무 canary 실패. 기존 노드에는 같은 부하 유지 | 다음 교체 0건. 인증 실패·잘못된 readiness·기동 실패를 별도 사유로 남긴다. |
| L3 한도·음성 대조 | 정상 45초 대기와 별도로 과거 10초 직행 조건을 비결제 시험 전용으로 재현. 다른 셀은 진행 요청을 45초보다 오래 멈춤 | 자발 종료와 의도적 기한 초과를 구분한다. 강제 종료군의 손실은 감추지 않고 정상군 통과 근거로 쓰지 않는다. |

### 업무 단위 결산

- 라우터에서 `runId, seq, generation, node, route, acceptedAt, responseEnd, status, disconnect`를 기록한다. 서버에서 `entered, committed, responseCommitted, claimBegin, claimCommit, applyCommit, shutdownPhase`를 기록한다. 요청 전송만으로 수락을 추정하지 않는다. 라우터·서버 어느 기록도 없는 누락은 실패다.
- 결제 식별자는 `checkout_id → payment_attempt.attempt_id → payment_recovery_job.payment_attempt_id`로 연결한다. 재시도 원본과 추가 시도, 서버에서 쓴 응답과 구매자가 끝까지 받은 본문을 구분한다. 구 노드의 요청 ID를 받지 못한 경우에도 시험용 순번과 서버 진입 로그로 매칭한다.
- PAID면 단일 판매자 기준 `CAPTURED` 1건, 대역의 고유 capture 효과 1건, `purchase_order` PAID, 저장 금액·통화 일치, `settlement_journal`의 같은 checkout 및 `source_refund_id IS NULL AND source_order_id IS NULL`인 매입 분개 1건, `settlement_entry`의 차변 합과 대변 합이 서로 같고 기대 금액과 일치해야 한다. 0원 양변을 통과시키지 않는다.
- 합성 재고는 시작 수량 대비 가용+예약+확정 수량 보존, 음수 0, 주문 수량 초과 확정 0이다. 원격 재고 셀에서는 workflow·location의 CLAIMED와 실제 예약 ID를 추가 대조한다. 로컬 재고만 쓴 셀에서 원격 인계 성공을 주장하지 않는다. 고객 미응답·외부 효과가 있는데 비결제 상태인 역방향 누락도 **전체 제출 키에서 출발**해 찾는다.

## 6. 측정 계획과 판정식

### 동일 조건

- **P 추정:** 각 셀마다 동일 데이터를 초기화하고 A/B1을 AB, BA, AB 순으로 3쌍 이상 실행한다. B2는 B1의 결함을 고정한 뒤 별도 B1/B2 3쌍으로 비교한다. seed 1337, 단일 판매자, 승인·매입 정상 지연 50ms/80ms를 대역의 **입력값**으로 고정한다. 정해진 장벽에 도달한 후에만 종료하며 임의 sleep으로 순서를 추정하지 않는다. 요청 키·결제 상태·FX·데이터·서비스 개수와 JVM 설정은 짝마다 동일하다. 작은 표본의 개별 시간·최댓값을 공개하고 결제 p99 개선을 주장하지 않는다.
- **L 추정:** 로컬 JDK 25, 동일 앱 2대(각 2 vCPU·1GiB), 주 PostgreSQL 18.6 1대, 주 풀 10씩, 전용 검색 풀·원격 예약·결제 호출 비활성. 한 판매자, 고유 구매자별 1개씩, 본 측정용 재고 1,000개. 별도 30초 예열 제외. `PUT /api/buyers/{buyerRef}/cart/items/{sellerId}/{skuId}`로 준비 후 `POST /api/buyers/{buyerRef}/cart/checkout`까지만 제출한다. `GET /api/checkouts/{id}`로 첫 RESERVED를 확인하고 종료한다. `/payment`·승인 복귀는 호출하지 않는다. 회원별 다른 입력과 공통 서명 키를 준비하고 checkout의 `Idempotency-Key`는 같은 업무를 재전송할 때만 재사용한다. 대역 서버도 없다.
- **L 표본:** 2세션/s × 180초 = 360개 신규 checkout, 8 VU 고정. 세션·조회·재시도를 구별하고 동일한 seed와 시퀀스를 재생한다. 재가입 검증 전에는 두 번째 제외를 강행하지 않는다. 정상·기존 연결·실패·10초 음성 대조를 나눠 3쌍 이상 반복한다. JVM GC·CPU, DB 획득 대기, 라우터 큐, 실제 가용 노드 수, 외부 실험 여부를 기록한다.
- **실행 무효:** 주입 장벽 미도달, 처리 0건, 상관관계 유실, 자원·seed·기준 코드가 다르거나 다른 실험과 겹친 경우다. 실패한 교체·응답 손실·수렴 지연은 무효가 아닌 실패로 보고한다. 실제 배포와 동등하지 않은 로컬 라우터·자식 JVM 관측의 한계를 명시한다.

### 마감과 대사

1. `client_loss = 수락 확인 후 본문 끝 미수신 / 서버 수락 요청`. 5xx를 응답 유실과 구별한다. `completion = 기준 상태와 모든 불변식을 만족한 고유 업무 / 제안한 고유 업무`. 미시작·HTTP 오류·202·분류된 미결·중복 입력을 별도 계수한다. 구간별 p50/p95/p99의 분모와 요청 수를 남기고 모든 짝의 차이를 보관한다.
2. `t_restore`는 장애 해제 신호가 실제로 적용된 시각이다. [기존 계산](../../load-tests/chaos/slo.py)처럼 3초 간격 canary가 두 번 연속 성공한 **첫 성공 시각**에서 `t_restore`를 뺀다. 두 번째 성공 확인 시각도 함께 적는다. P에서는 별도 요청 쌍으로 결제 프로토콜 재개 여부만 판정하고, L에서는 비결제 예약을 확인한다. P에서 반복 부하를 생성하지 않는다. 연속 성공이 없으면 미관측 실패이지 0초가 아니다.
3. **추정 마감:** 일회성 장애 셀의 고정 관찰 창은 해제 뒤 `30 + 60 + 41 + 2 + 2×1 + 15 + 10 = 160초`다. 순서대로 신규 가용 지연·복구 임대·호출 선점·최초 poll·두 poll·초기 재예약 여유·관측 여유다. 병렬 구간도 보수적으로 더한 **실험 종료선**이지 시스템의 수렴 보장이 아니다. 장기 backoff 셀은 15초 대신 900초로 잡아 1,045초로 사전 분리한다. 해당 창을 넘는 미결은 상태·다음 가용 시각을 기록하고 수렴 실패로 남긴다.
4. 시험 종료 시 `PAID 일치 / 정상 취소·실패 / 구매자 대기 / 운영 검토 / 자동 재시도 대기 / 미분류`가 전체 고유 키 수와 일치해야 한다. 각 셀이 의도한 대기·검토 상태만 허용한다. 실제 24시간 경계는 별도 재시도 예산 회귀 시험의 증거로만 사용한다.

### 기존 회귀 명령: 후속 실행

워크트리 루트에서 실행한다. JDK 25와 Docker 준비, 실제 결제사 환경변수 미상속, 고유 시험 DB를 전제로 한다. 아래 명령은 이번 계획 작성 중 미실행이다.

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

신규 JUnit 실행기는 `DRAIN_*`를 환경에서 읽고 P의 시나리오를 수행한다. 기본 정기 CI에서는 긴 프로세스 셀을 명시적으로 구별하고, 선택 실행 시 0건·전부 skip이면 실패시킨다. L 하네스는 기준 SHA를 `git archive`로 격리 빌드하고 후보와 공통 시험 계측만 적용한다. 앱의 Git 브랜치를 바꾸지 않는다.

```sh
export ATLAS_MEASURE_LOCK="$(git rev-parse --path-format=absolute --git-common-dir)/../.omp/scripts/measure-lock.sh"
test -x "$ATLAS_MEASURE_LOCK" || exit 1
export DRAIN_OUT="$PWD/.local/out/issue-1337/$(date -u +%Y%m%dT%H%M%SZ)"
export DRAIN_SEED=1337 DRAIN_PAIRS=3 DRAIN_ARMS=A,B1
bash load-tests/rolling-drain/run.sh --mode protocol --out "$DRAIN_OUT"
./gradlew clean check
bash load-tests/rolling-drain/run.sh --base 5d9d63ac27686c341274003c651ff2b2214ff9a0 --mode reservation-only --pairs 3 --seed 1337 --rate 2 --duration 180 --grace 45 --out "$DRAIN_OUT/L"
python3 -B load-tests/rolling-drain/judge.py --input "$DRAIN_OUT" --canary-seconds 60 --grace-seconds 45
```

P·L 실행기는 같은 호스트의 공유 잠금을 서로 다른 실행별 태그로 순차 획득한다. P의 소유자 검사는 Testcontainers 기동 전에 수행한다. 측정 잠금은 acquire·release 호출에만 `ATLAS_MEASURE_NO_DOCKER=1`을 붙여 호스트 전체 볼륨 정리를 막는다. `docker ps` 성공과 동일한 Docker 컨텍스트를 먼저 확인하고 `env -u ATLAS_MEASURE_NO_DOCKER "$ATLAS_MEASURE_LOCK" guard "$TAG"`로 실제 소유 라벨을 검사한다. 타 작업·소유권 불명·잠금 부재 시 중단한다. 주기적 heartbeat와 종료 시 소유 태그 확인을 유지하며 전역 prune은 금지한다.

## 7. 관측·중단·복구와 의존성

- **관측:** `atlas.payment.recovery.stage.jobs`, `atlas.payment.recovery.stage.oldest_due_age_seconds`, `atlas.payment.recovery.poll.failures`, `atlas.payment.recovery.duration`, `atlas.queue.claim.duration{queue="payment_recovery_job"}`를 [대시보드](../../grafana/dashboards/atlas-reliability.json)에 시간축으로 연결한다. 공유 DB gauge는 노드합이 아닌 max, counter는 프로세스 재기동 전·후 증가량으로 읽는다. 임대와 수락의 정확한 시점은 gauge가 아니라 이벤트·커밋 증거로 판정한다.
- **로그:** `run/cell/node/phase/requestId/checkoutHash/attemptHash/jobHash/leaseFingerprint`와 단조 경과 시간·DB 시각을 묶는다. 원문 승인 토큰·URL 쿼리·인증키·구매자 정보는 저장하지 않는다. 메트릭 차원은 `arm, phase, stage, result` 등 유한 집합으로 제한한다.
- **중단선:** 확인 뒤 새 선점이나 수락, 수락 응답 유실, 재가입 실패, 강제 종료, 중복 효과·재고·원장 위반 중 하나라도 관측되면 해당 정상 교체를 실패로 확정하고 다음 대상 제외를 멈춘다. 채증을 위해 정상 생존 노드의 상태 확인·인계 관찰은 계속한다.
- **복구 순서:** 정상 서버로 신규 유입 고정 → 교체 중인 서버의 신규 진입은 계속 차단 → 기존 checkout 및 provider 효과 대조 → lease 만료와 복구 진행 확인 → 상태·금액 불명이면 기존 검토 절차로 격리 → 이전 확인 빌드를 새 프로세스로 기동 → readiness·정상 업무 canary 둘 다 확인 후 단계적 재합류. 종료한 JVM의 임의 재개, 강제 lease 삭제, 같은 거래의 새 결제 생성, 수동 원장 보정은 하지 않는다.
- **연관:** #1336의 DB 예산은 실험 유효성을 위한 통제 조건이며 코드 선행 아님. #1334와 `SchedulingConfiguration`·복구 주기를 공유하므로 별도 청구 지연 실험은 동시에 실행하지 않는다. #1342 적용 전·후의 승인 선점 계약은 기준 SHA·실험군을 완전히 분리해 재검증하고, #1344는 신규 FX 시각을 고정한다. `f0b2da1e`는 별도 로컬 작업이며 합류하면 복구·상태 전이를 다시 대조한다.

### 완료 조건

- [ ] P0~P9와 L0~L3의 입력·실제 장벽·응답·외부 효과·업무 적용 원장을 남기고 기존 시험과 달라진 검증 범위 설명
- [ ] P3b에서 건별 검사 없는 변이의 두 번째 선점이 실패로 포착되고, B2에서 같은 두 번째 일감은 구 노드가 아닌 생존 노드가 이어받음을 입증
- [ ] 최초/마지막 수락·선점, TERM부터 종료, 대체 노드 경로 확인, canary와 기존 미결 해소 시간을 나눠 공개
- [ ] 단일 노드 대조, 반복 실패와 무효 사유, 비결제 부하 결과 및 **미검증인 결제 포함 실부하**를 구분. 의도한 끊김과 의도치 않은 유실을 섞지 않음
- [ ] `.local/out/issue-1337/`에 JUnit XML, 판정 JSON, 원자료·그래프·설정 해시 보관. [증거 기준](../00-governance/change-evidence-standard.md)에 따라 신규 EXP 및 선택 근거 ADR의 번호는 통합 직전 확인
- [ ] `docs/operations-guide.md`에 중단·재합류 절차와 2초/30초 구분 기록. 새 EXP는 `docs/03-experiments/traffic-audit-2026-12.jsonl` 행 및 `python3 load-tests/generate-traffic-inventory.py` 결과와 함께 관리. [PR 양식](../../.github/PULL_REQUEST_TEMPLATE.md)의 검증·한계·복구 근거 연결

### 구현 후 변경 근거

- 제어 명령: 직접 Gradle 실행 대신 공유 잠금·Docker 소유권 검사와 JUnit 실행 수 확인을 포함한 `run.sh --mode protocol`
- 자식 JVM: 다른 통합 시험의 `@Configuration` 혼입을 막기 위해 `main` 클래스 경로와 `PaymentDrainNode`만 사용
- P3b: private `process` 변경 없이 첫 처리 반환 직후, 다음 `claimNextDue` 진입 직전에 장벽 설정. 두 번째 선점과 첫 처리 사이의 DB 트랜잭션 종료 확인
- B2: 변이와 건별 진입 차단은 시험 전용. B1의 실제 문제와 운영 신호 경로 확인 전 기본 동작 변경 보류
- L: 호스트 자식 JVM의 활성 프로세서 2개·힙 512MiB 지정. 전용 CPU·메모리 격리나 운영 용량을 입증하지 않는 기능 시험
- 통합: #1334의 첫 poll·최초 가용 시각 설명, #1336의 풀 설정, #1342의 결제 대역, #1344의 환율 시각과 재대조 필요

## 8. RDD 기록

**이력서 한 줄 초안(실측 전):** 서버 교체 중 결제 응답 손실·복구 공백 위험 → 유예 연장과 수신 제외·건별 선점 중단 비교 → 실제 프로세스 인계와 업무별 대사 선택 → 로컬 통합 시험에서 정상 종료 45초 이내·응답 유실과 중복 금전 효과 0건 목표(추정).

1. 왜 프로세스가 종료됐고 원장이 맞는 것만으로 고객 요청이 안전했다고 할 수 없는가?
2. 수신 제외만으로 충분한 경우와 배치 안의 개별 선점까지 막아야 하는 경우는 어떻게 구별하는가?
3. 외부 매입 직후 응답을 잃고 대체 노드까지 준비되지 않으면 어떤 순서로 거래를 확인하고 복구하는가?
