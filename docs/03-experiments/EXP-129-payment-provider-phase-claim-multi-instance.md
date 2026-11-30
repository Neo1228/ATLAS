# EXP-129: 같은 payment attempt의 provider phase를 여러 JVM에서 한 번만 실행한다

- 상태: ✓ 완료
- 날짜: 2026-11-30
- 관련: [Issue #795](https://github.com/Neo1228/ATLAS/issues/795), [ADR-0120](../02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md), [ADR-0107](../02-decisions/adr/ADR-0107-multi-instance-shared-state-guards.md), [EXP-118](EXP-118-multi-instance-assumption-audit.md)

## 문제 한 문장

JVM 내부 `OwnerLockRegistry`는 다른 JVM을 막지 못하므로 같은 `CAPTURE_PENDING` payment attempt를 동시에 읽은 두 인스턴스가 같은 provider capture 요청을 보낼 수 있다.

## 사전 등록과 가설

Issue #795에 시나리오와 성공 기준을 첫 회귀 시험 전에 기록했다.

| 구분 | 사전 조건 / 예측 | 반증 조건 |
|---|---|---|
| 기준 근거 | EXP-118 실제 bootJar 2-instance 실험에서 100 request ID당 capture 호출 113·112건(base)과 126·110건(fix), 1 instance는 100건 | 이 값은 과거의 cross-process workload 근거이며 이번 통합시험 수치로 재해석하지 않음 |
| H1 수정 전 | 한 attempt를 두 독립 lock registry가 같은 PostgreSQL을 통해 동시에 처리하고 첫 provider 호출을 멈추면 두 번째 provider 호출도 시작 | 수정 전 provider call count가 1이면 재현 실패 |
| H2 수정 후 | 첫 provider call 중 살아 있는 DB claim이 있으면 두 번째 service instance는 진행 중 결제 상태를 반환하고 provider call count는 1 | provider call count가 2 이상이거나 두 번째 호출이 provider를 실행하면 실패 |
| H3 복구 | claim expiry가 지난 attempt는 새 owner가 다시 claim해 provider call 1회로 끝내고, 완료 뒤 claim token을 비움 | 재claim 불가, 상태가 terminal로 수렴하지 않음, token 잔류 |

## 방법

- PostgreSQL 18.6 Testcontainers 하나와 같은 DB를 공유하는 `PaymentServiceImpl` 두 인스턴스를 만들었다. 두 인스턴스에는 별개의 `OwnerLockRegistry`를 주입해 cross-JVM 메모리 경계를 결정적으로 모사했다. 실제 OS process 두 개를 다시 띄우는 실험은 하지 않았으며, 그 배포 수준의 기존 수치는 EXP-118에 있다.
- 두 번의 동시 capture 요청 중 첫 provider stub을 latch로 멈춰 두 번째 요청이 도착할 때 claim이 살아 있게 했다. `Thread.sleep`이나 지연값 추정 대신 latch 도착을 사용했다.
- 별도 복구 시험은 DB claim expiry를 과거 시각으로 만들고 provider 호출, 완료 상태, claim 해제를 확인했다.
- 이 시험은 호출 수와 상태를 단정하는 correctness 시험이다. latency·throughput 성능 수치는 측정하지 않았다.

## 결과

| 시험 | 수정 전 | 수정 후 |
|---|---|---|
| 활성 claim 동안 독립 service instance 2개의 동시 capture | `separateInstanceLocksAllowOnlyOneCaptureCall`이 기대 1회, 실제 2회로 실패 | 같은 시험 통과, provider call 1회 |
| 만료 claim 회수 | 별도 claim이 없어 회수 계약 미검증 | `expiredProviderCallClaimCanBeReclaimed` 통과, provider call 1회, payment `CAPTURED`, claim token null |
| 기존 인스턴스 간 중재 시험(`PaymentLifecycleIntegrationTest.captureClaimLetsOnlyOneInstanceCallPayPalAndKeepsTerminalState`) | 같은 capture를 두 인스턴스가 각각 호출해 provider capture 2회를 전제로 했다 | 새 불변식으로 고쳐 통과: claim이 살아 있는 동안 capture 1회, 두 번째 요청은 `CAPTURE_PENDING`, 성공 확정 뒤 재시도도 provider를 부르지 않고 `CAPTURED` |
| 만료된 claim의 늦은 provider 응답(`lateCaptureResultFromExpiredClaimIsRejectedByTokenFence`) | token fence가 없으면 늦은 CAPTURED가 상태와 capture id를 쓴다 | claim을 중간에 만료시켜 두 번째 인스턴스가 `CAPTURE_PENDING`(terminal 아님)까지만 진행하게 하고, 첫 호출의 늦은 응답 뒤에도 상태가 `CAPTURE_PENDING`, capture id가 null임을 확인. terminal 단락이 아니라 token fence만 막을 수 있는 구성 |
| 승인 만료 sweep과 진행 중 claim(`expiredApprovalSweepDoesNotVoidWhileAnotherInstanceOwnsTheClaim`) | claim이 없던 시절에는 pending이 곧 '승인 전'이라 VOIDED로 닫아도 됐다 | 다른 인스턴스가 claim을 쥔 동안 `resolveExpiredApproval`은 VOIDED로 닫지 않고 `AUTHORIZATION_PENDING`을 유지한다 |
| 실행 결과 | 수정 전 재현 1건 | `CrossInstancePaymentRaceTest` 3 tests와 `PaymentLifecycleIntegrationTest` 전체가 0 failures, 0 errors. Active-claim guard를 변이로 제거하면 기대 1·실제 2로 실패했고, token fence를 제거하면 늦은 응답 시험이 `expected CAPTURE_PENDING but was CAPTURED`로 실패했으며, 원복 뒤 재실행을 통과 |

수정 후에는 `payment_attempt` 행 잠금과 `clock_timestamp()`로 claim owner를 정하고, PayPal token·resource HTTP 호출 모두 기존 connect/read timeout을 사용한다. 기본값 connect 2초/read 10초일 때 claim expiry는 `3 × (2+10) + 5 = 41초`다(token 1회 + resource 최대 2회). provider HTTP는 claim 저장 transaction이 끝난 뒤 실행한다. finalize는 같은 claim token일 때만 상태를 쓰고 token을 해제한다.

## 한계와 운영 적용 범위

- 이번 시험의 두 service instance는 한 JVM 안에서 별도 lock registry를 가진다. 다른 JVM이 독립 메모리를 가진다는 조건은 모사하지만, OS process간 네트워크와 full bootJar 배포를 재측정하지는 않았다. 실제 2-instance 호출 수의 기준은 EXP-118이며, 그 수치를 수정 후 결과로 바꿔 쓰지 않는다.
- 기존 PayPal `PayPal-Request-Id` idempotency는 claim lease보다 늦게 돌아온 provider 응답, 프로세스 종료, rolling upgrade의 혼합 old/new jar 구간에서 금전 효과를 보호하는 보조 안전장치다. Old jar는 V22 열을 모른다. 호출 수 보장은 모든 app replica가 claim-capable jar로 올라간 뒤다.
- 기본 41초 lease가 provider timeout보다 짧거나, OAuth token call 경로가 동일 timeout을 적용하지 않는다는 증거가 나오면 lease 산식을 다시 측정한다. 현재 코드에서는 OAuth token client와 PayPal resource client가 동일한 connect/read 값으로 제한된다.
- 운영 호출 중복의 새 계측은 포함하지 않았다. 같은 operation의 중복이 운영에서 1건이라도 확인되면 해당 request ID, replica 수, call duration과 claim token 상태를 모아 재현한다.
