# ADR-0120: 결제 provider 단계의 동시 실행은 PostgreSQL claim으로 인스턴스 간 차단한다

- 상태: 결정(가정)
- 날짜: 2026-11-30
- 관련: [Issue #795](https://github.com/Neo1228/ATLAS/issues/795), [EXP-129](../../03-experiments/EXP-129-payment-provider-phase-claim-multi-instance.md), [ADR-0107](ADR-0107-multi-instance-shared-state-guards.md), [ADR-0106](ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md)

## 문제

`OwnerLockRegistry`는 JVM 안에서만 유효하다. 현재 payment phase는 짧은 DB transaction에서 `payment_attempt`를 잠그고 `*_PENDING`으로 바꾼 뒤 transaction을 끝내고 PayPal을 호출한다. 다른 JVM의 요청도 `CAPTURE_PENDING`을 실행 가능한 상태로 읽을 수 있어 같은 capture가 provider로 중복 전송된다. EXP-118의 bootJar 2-instance run에서 request ID 100개당 capture 호출이 110~126건이었고, 1 instance에서는 100건이었다. PayPal의 고정 request ID가 금전 효과를 흡수했지만 중복 HTTP 호출과 부하가 남았다.

## 결정

1. `payment_attempt` 행에 nullable `provider_call_claim_token`과 `provider_call_claim_until`을 둔다(V22). 신규 상태는 영속 DB가 소유한다.
2. `reservePhase`는 `payment_attempt` 행을 `PESSIMISTIC_WRITE`로 잠근 뒤 `clock_timestamp()`를 읽는다. 살아 있는 claim이 있으면 현재 결제 상태를 반환하고 provider를 부르지 않는다. 비어 있거나 만료된 claim이면 UUID token과 만료 시각을 같은 짧은 transaction에서 저장한다.
3. OAuth token 요청과 PayPal resource 요청 모두 기존 `atlas.payment.paypal.connect-timeout`·`read-timeout`을 사용한다. claim lease는 token 1회와 resource 최대 2회, 세 구간의 상한 합에 5초 여유를 더한다. 기본값은 connect 2초, read 10초이므로 lease는 41초다. 이 설정 키를 새로 만들거나 환경변수를 추가하지 않는다.
4. DB transaction이 commit된 뒤에만 provider HTTP 요청을 실행한다. 결과 반영 때는 claim token이 여전히 현재 token일 때만 상태를 바꾸고 claim을 지운다. 만료 뒤 새 owner가 claim을 얻었다면 이전 응답은 상태를 덮어쓰지 않는다.
5. 만료된 claim은 기존 payment recovery 흐름에서 재획득할 수 있다. 같은 PayPal request ID와 기존 reconciliation은 네트워크 응답 불명 또는 프로세스 종료 뒤 금전 효과 중복을 방지하는 보조 안전장치로 유지한다. 승인 만료 sweep(`resolveExpiredApproval`)은 claim이 살아 있는 동안 그 attempt를 `VOIDED`로 닫지 않는다. 진행 중인 `/authorize`가 만든 authorization id를 잃으면 나중에 void할 대상도 잃기 때문이다.
6. `OwnerLockRegistry`는 같은 JVM 안의 경합을 줄이는 효율 장치로 유지한다. correctness는 PostgreSQL claim에 의존한다. `completeApproval`은 PayPal order GET 조회로 claim을 잡지 않지만, 다른 인스턴스가 claim을 쥐고 있으면 `finalizePhase`가 상태를 쓰지 않고 현재 상태를 돌려준다. 조회 호출 자체는 중복될 수 있으며, 이 ADR은 조회 횟수 단일화를 주장하지 않는다.

## 대안과 절충

| 대안 | 근거 | 결정 |
|---|---|---|
| JVM `OwnerLockRegistry`만 유지 | EXP-118에서 2 instances가 100개 operation에 110~126 provider calls를 보냄 | 기각: 다른 JVM을 직렬화하지 못함 |
| DB row lock을 provider HTTP가 끝날 때까지 유지 | provider 요청은 현재 read timeout 10초까지 걸릴 수 있음; 장기 transaction은 DB connection과 row lock을 점유하고 AGENTS.md의 provider network call 경계와 충돌 | 기각 |
| Redis distributed lock 추가 | PostgreSQL이 이미 payment state의 정본이고 동시성 제어도 제공. 이 변경만으로 ADR-0053의 별도 Redis 도입 gate를 통과했다는 근거 없음 | 기각 |
| PostgreSQL claim + provider HTTP outside transaction | 짧은 transaction에서 claim과 상태를 저장하고, provider 호출은 외부에서 실행. 만료 claim으로 종료 후 복구 가능 | 채택 |

### 정량 비교 (확인한 설정값 기준)

전제: 앱 3대, Tomcat 스레드 40, Hikari 기본 풀 10, `connection-timeout` 500ms, `lock_timeout` 5초, `statement_timeout` 30초, PayPal connect 2초·read 10초. 같은 결제 시도에 중복 요청 2건이 100개 시도에 붙는 시나리오에서 기대 provider 호출은 100건이다.

| 안 | 기대 provider 호출 | DB 연결 점유 | 새 장애 영역 | 판정 |
|---|---|---|---|---|
| JVM `synchronized` | 110~126건(EXP-118 실측, 2대) | 해당 없음 | 없음 | ✗ 기각 |
| 현재: 행 잠금 + token/expiry claim | 100건 | claim transaction이 1~2ms라고 두면 평균 점유 = 초당 시도 수 × 1.5ms. 1,000건/초에서 약 1.5개(풀 10의 15%), 2,000건/초에서 약 3개(30%). **측정 전 산술 추정**이며 동시 중복이 몰리는 순간의 피크는 이보다 높다 | 없음 | ✓ 채택 |
| provider HTTP 동안 행 잠금 유지 | 100건 | provider 호출 1건이 최대 10초 동안 연결 1개 점유. 동시 결제 10건이면 풀 10개가 모두 잠겨 이후 요청은 500ms 뒤 503 | 없음 | ✗ 기각: 동시 결제 10건에서 처리량 상한 |
| 단일 조건부 `UPDATE … RETURNING` | 100건 | 같은 transaction을 명령 1개 줄임 | 없음 | ✗ 보류: 현재 경로도 3개 문장이고, 상태 술어를 SQL에 복제하지 않으려면 Java 가드를 그대로 둬야 해 이득이 반올림 오차 수준 |
| `pg_try_advisory_xact_lock` 단독 | 100건 | transaction 종료 시 풀리므로 provider 호출 전에 해제된다 | 없음 | ✗ 기각: `CAPTURE_PENDING`을 배제하지 못함 |
| session advisory lock | 100건 | provider 호출 동안 연결 고정. 만료 없음 | 없음 | ✗ 기각: 행 잠금 유지와 같은 풀 고갈 + PgBouncer transaction 모드에서 상호 배제 실패(EXP-118 S칸) |
| Redis `SET NX PX` | 100건 | DB 점유는 현재 안과 같다 | Redis 가용성·DB 상태와의 fencing | ✗ 기각: ADR-0053 gate 미충족. 이 claim이 DB를 병목으로 만든다는 측정이 아직 없다 |
| Kafka keyed 단일 소비 | 100건 이상(재시도 시) | DB 부담은 같음 | broker·consumer 지연 | ✗ 기각: 동기 API 계약 위반, exactly-once 외부 효과 불가 |

## 결과와 위험

- 두 개 이상의 JVM이 같은 payment attempt를 동시에 처리해도 살아 있는 claim 동안 provider phase를 한 owner만 실행한다. 이 문장은 lock registry를 분리한 service instance 두 개로 확인했고, 실제 OS process 2대의 호출 수는 아직 재측정하지 않았다(EXP-129 한계).
- 중복 요청은 진행 중 상태(`CAPTURE_PENDING` 등)를 반환할 수 있어, 호출자가 즉시 최종 상태 대신 기존 pending contract를 볼 수 있다.
- Provider timeout보다 오래 걸리는 호출이 claim 만료를 넘으면 새 owner가 재시도해 HTTP 호출이 겹칠 수 있다. 기본 HTTP timeout 기준 41초 lease와 기존 30초 recovery initial delay를 사용한다. 안정된 PayPal request ID가 금전 중복을 막지만 중복 호출 수는 늘 수 있다. configured call limit 안에서도 claim 만료 후 중복이 생기거나 production에서 같은 operation provider call이 두 번 이상 관측되면 timeout·lease 관계와 token call 경계를 다시 측정한다.
- rolling upgrade 중 이전 jar는 새 claim 열을 무시할 수 있다. 혼합 배포 구간의 중복 provider 호출은 완전히 차단된다고 주장하지 않으며, 기존 PayPal idempotency가 효과를 보호한다. claim 기반 호출 수 보장은 모든 app replica가 새 jar로 올라간 뒤 성립한다.
- V22는 nullable 열과 pair-check constraint만 추가한다. 이전 jar는 새 열을 무시하며, rollback은 이전 애플리케이션 jar로 가능하고 열은 제거하지 않는다.
- 남은 비대칭: `withOwnerLock`은 `performPhase` 전체를 감싸므로 **같은 인스턴스**의 중복 요청은 JVM 모니터에서 provider 응답(최대 read timeout 10초)까지 Tomcat 스레드를 붙잡고, **다른 인스턴스**의 중복 요청은 claim에서 즉시 진행 상태를 받는다. correctness는 claim이 지키므로 이 차이는 지연·스레드 점유 문제다. 한 결제 시도에 20개 중복이 같은 인스턴스에 몰리면 스레드 19개가 최대 10초 묶인다. 락 순서(EXP-105 변이 시험)를 건드리지 않고 `withOwnerLock` 범위만 provider 호출 밖으로 줄이는 후속 작업으로 분리한다. claim 도입으로 같은 인스턴스 중복이 5초 안에 두 번 관측되면 그때 재검토한다.
- 승인 대기 worker의 동작: claim이 살아 있는 동안 `resolveExpiredApproval`은 pending을 돌려주므로 worker는 `waitForBuyer`로 job을 `WAITING_FOR_BUYER`에 두고, 다음 poll의 `resumeExpiredApprovalWaits`가 deadline 경과로 다시 `PENDING`에 올린다. claim 만료(최대 41초)까지 1초 간격으로 같은 job을 재청구한다. 정확성 손상은 없고 `waitForBuyer`는 `attempt_count`를 쓰지 않지만, `claimNextDue(1, …)` 단일 슬롯에서 그 job이 다른 복구를 잠시 앞지를 수 있다. 이 루프를 버그로 오진하지 않도록 여기에 적는다.

## 재검토 조건

1. 두 독립 JVM/lock registry가 같은 DB를 사용할 때 provider call count가 같은 operation에서 1을 넘으면 claim/lease 경계를 재검토한다.
2. provider call이 `3 × (connect timeout + read timeout) + 5s`보다 오래 살아 있거나 token exchange에 이 제한이 적용되지 않는 증거가 생기면 lease를 조정하고 timeout 통합시험을 추가한다.
3. rolling 배포에서 old/new 혼합 replica의 중복 호출이 운영비나 rate limit을 넘으면 배포 전 claim-capable version 전체 전환 절차를 따로 설계한다.
