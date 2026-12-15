# EXP-129: 같은 payment attempt의 provider phase를 여러 JVM에서 한 번만 실행

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 상태: ✓ 완료
- 날짜: 2026-11-30
- 관련: [Issue #795](https://github.com/Neo1228/ATLAS/issues/795), [ADR-0120](../02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md), [ADR-0107](../02-decisions/adr/ADR-0107-multi-instance-shared-state-guards.md), [EXP-118](EXP-118-multi-instance-assumption-audit.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | - |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Correctness tests; no rate |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- cross-instance capture 1회: `측정`(`CrossInstancePaymentRaceTest` 3 tests, guard 변이 제거 시 기대 1 / 실제 2로 실패)
- 만료 claim 회수: `측정`(`expiredProviderCallClaimCanBeReclaimed`, provider call 1회 / token null)
- 실제 2-JVM 호출 수: `측정`(EXP-118 113,112 → 126,110, #798 캡처 BEFORE 196 / AFTER 100)
- latency / throughput: `설계상 제외`(correctness 시험 범위, 별도 성능 실험 대상)
- 운영 중복 계측: `운영 게이트`(중복 1건 확인 시 request ID, replica 수, claim token 수집 후 재현)
- rolling upgrade old/new jar 구간: `운영 게이트`(모든 replica claim-capable jar 배포 뒤 호출 수 보장)

## 문제 한 문장

JVM 내부 `OwnerLockRegistry`는 다른 JVM을 막지 못하므로 같은 `CAPTURE_PENDING` payment attempt를 동시에 읽은 두 인스턴스의 같은 provider capture 요청 전송 가능성

## 사전 등록과 가설

Issue #795에 시나리오와 성공 기준을 첫 회귀 시험 전에 기록

| 구분 | 사전 조건 / 예측 | 반증 조건 |
|---|---|---|
| 기준 근거 | EXP-118 실제 bootJar 2-instance 실험에서 100 request ID당 capture 호출 113, 112건(base)과 126, 110건(fix), 1 instance는 100건 | 이 값은 과거의 cross-process workload 근거이며 이번 통합시험 수치로 재해석 금지 |
| H1 수정 전 | 한 attempt를 두 독립 lock registry가 같은 PostgreSQL을 공유하면서 동시에 처리하고 첫 provider 호출을 멈추면 두 번째 provider 호출도 시작 | 수정 전 provider call count가 1이면 재현 실패 |
| H2 수정 후 | 첫 provider call 중 살아 있는 DB claim이 있으면 두 번째 service instance는 진행 중 결제 상태를 반환하고 provider call count는 1 | provider call count가 2 이상이거나 두 번째 호출이 provider를 실행하면 실패 |
| H3 복구 | claim expiry가 지난 attempt는 새 owner가 다시 claim해 provider call 1회로 끝내고, 완료 뒤 claim token 해제 | 재claim 불가, 상태 terminal 미수렴, token 잔류 |

## 방법

- PostgreSQL 18.6 Testcontainers 하나와 같은 DB를 공유하는 `PaymentServiceImpl` 두 인스턴스 구성. 두 인스턴스에는 별개의 `OwnerLockRegistry`를 주입해 cross-JVM 메모리 경계를 결정적으로 모사. 실제 OS process 두 개를 다시 띄우는 실험은 미실시이며, 그 배포 수준의 기존 수치는 EXP-118
- 두 번의 동시 capture 요청 중 첫 provider stub을 latch로 멈춰 두 번째 요청 도착 시점에 claim이 살아 있도록 구성. `Thread.sleep`이나 지연값 추정 대신 latch 도착 사용
- 별도 복구 시험은 DB claim expiry를 과거 시각으로 만들고 provider 호출, 완료 상태, claim 해제 확인
- 이 시험은 호출 수와 상태를 단정하는 correctness 시험. latency, throughput 성능 수치는 `설계상 제외`(correctness 시험 범위)

```mermaid
sequenceDiagram
    participant A as 첫 service instance
    participant DB as PostgreSQL 18.6
    participant B as 두 번째 service instance
    participant P as provider stub

    A->>DB: payment_attempt 행 잠금, clock_timestamp()로 claim owner 결정
    Note over A,DB: claim 저장 transaction 종료 뒤 provider HTTP 실행
    A->>P: capture 요청, token 1회
    Note over P: 첫 provider stub을 latch로 정지
    B->>DB: 같은 attempt의 capture, claim 시도
    DB-->>B: 살아 있는 claim
    B-->>B: 진행 중 결제 상태 CAPTURE_PENDING 반환, provider 호출 없음
    Note over A,B: provider call count 1
    Note over A,B: claim expiry = 3 × (2+10) + 5 = 41초, token 1회 + resource 최대 2회
    Note over A,DB: lease 만료와 claim expiry 경과
    alt 별도 복구 시험
        B->>DB: 만료 claim 재claim
        DB-->>B: 새 claim token
        Note over B: provider call 1회, payment CAPTURED, claim token null
    else token fence 시험
        B->>DB: 만료 claim 재claim
        DB-->>B: 새 claim token
        Note over B: CAPTURE_PENDING까지만 진행
        P-->>A: 늦은 capture 응답
        Note over A,DB: 같은 claim token이 아니면 상태 미기록, 상태 CAPTURE_PENDING, capture id null
    end
```

## 결과

| 시험 | 수정 전 | 수정 후 |
|---|---|---|
| 활성 claim 동안 독립 service instance 2개의 동시 capture | `separateInstanceLocksAllowOnlyOneCaptureCall`이 기대 1회, 실제 2회로 실패 | 같은 시험 통과, provider call 1회 |
| 만료 claim 회수 | 별도 claim이 없어 회수 계약 검증 대상 아님 | `expiredProviderCallClaimCanBeReclaimed` 통과, provider call 1회, payment `CAPTURED`, claim token null |
| 기존 인스턴스 간 중재 시험(`PaymentLifecycleIntegrationTest.captureClaimLetsOnlyOneInstanceCallPayPalAndKeepsTerminalState`) | 같은 capture를 두 인스턴스가 각각 호출해 provider capture 2회를 전제로 한 시험 | 새 불변식으로 고쳐 통과: claim이 살아 있는 동안 capture 1회, 두 번째 요청은 `CAPTURE_PENDING`, 성공 확정 뒤 재시도도 provider를 부르지 않고 `CAPTURED` |
| 만료된 claim의 늦은 provider 응답(`lateCaptureResultFromExpiredClaimIsRejectedByTokenFence`) | token fence가 없으면 늦은 CAPTURED가 상태와 capture id를 기록 | claim을 중간에 만료시켜 두 번째 인스턴스가 `CAPTURE_PENDING`(terminal 아님)까지만 진행하게 하고, 첫 호출의 늦은 응답 뒤에도 상태가 `CAPTURE_PENDING`, capture id가 null임을 확인. terminal 단락이 아니라 token fence만 차단 가능한 구성 |
| 승인 만료 sweep과 진행 중 claim(`expiredApprovalSweepDoesNotVoidWhileAnotherInstanceOwnsTheClaim`) | claim이 없던 시절에는 pending이 곧 '승인 전'이라 VOIDED 종료 허용 | 다른 인스턴스가 claim을 쥔 동안 `resolveExpiredApproval`은 VOIDED로 닫지 않고 `AUTHORIZATION_PENDING` 유지 |
| 실행 결과 | 수정 전 재현 1건 | `CrossInstancePaymentRaceTest` 3 tests와 `PaymentLifecycleIntegrationTest` 전체가 0 failures, 0 errors. Active-claim guard를 변이로 제거하면 기대 1, 실제 2로 실패했고, token fence를 제거하면 늦은 응답 시험이 `expected CAPTURE_PENDING but was CAPTURED`로 실패했으며, 원복 뒤 재실행을 통과 |

실제 JVM 2대 실행 캡처(#798 뒤 EXP-132 재측정, `load-tests/multi-instance/run.sh`를 `vhs`로 녹화한 마지막 프레임):

| BEFORE(rollback) | AFTER(#798) |
|---|---|
| ![BEFORE capture 196](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-798/before-last.png) | ![AFTER capture 100](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-798/after-last.png) |

*도구: 실제 2대 실행 세션의 `vhs` 프레임(verdict 포함). window: N=100, JVM 2대, 로컬 PayPal 계수 스텁, 실제 Sandbox 자금 이동 없음, BEFORE 1회, AFTER 2회. BEFORE는 capture 196건, ID당 0/1/≥2 = 0/4/96, AFTER는 100건, 0/100/0. 한계: 이 캡처는 EXP-132의 별도 실행이고, 이 문서 표의 값은 통합시험의 provider call count와 EXP-118의 113, 112/126, 110이므로 캡처 수치를 이 문서 판정으로 재해석 금지.*

수정 후에는 `payment_attempt` 행 잠금과 `clock_timestamp()`로 claim owner를 정하고, PayPal token, resource HTTP 호출 모두 기존 connect/read timeout 사용. 기본값 connect 2초/read 10초일 때 claim expiry는 `3 × (2+10) + 5 = 41초`(token 1회 + resource 최대 2회). provider HTTP는 claim 저장 transaction 종료 뒤 실행. finalize는 같은 claim token일 때만 상태를 쓰고 token 해제

## 한계와 운영 적용 범위

- 이번 시험의 두 service instance는 한 JVM 안에서 별도 lock registry 보유. 다른 JVM의 독립 메모리 조건은 모사하지만, OS process간 네트워크와 full bootJar 배포는 미재측정. 실제 2-instance 호출 수의 기준은 EXP-118이며, 그 수치의 수정 후 결과 전환 금지
- 기존 PayPal `PayPal-Request-Id` idempotency는 claim lease보다 늦게 돌아온 provider 응답, 프로세스 종료, rolling upgrade의 혼합 old/new jar 구간에서 금전 효과를 보호하는 보조 안전장치. Old jar는 V22 열 미인지. 호출 수 보장은 모든 app replica의 claim-capable jar 배포 뒤
- 기본 41초 lease가 provider timeout보다 짧거나, OAuth token call 경로의 동일 timeout 미적용 증거 확인 시 lease 산식 재측정. 현재 코드에서는 OAuth token client와 PayPal resource client가 동일한 connect/read 값으로 제한
- 운영 호출 중복의 새 계측은 미포함. 같은 operation의 중복이 운영에서 1건이라도 확인되면 해당 request ID, replica 수, call duration과 claim token 상태를 모아 재현
