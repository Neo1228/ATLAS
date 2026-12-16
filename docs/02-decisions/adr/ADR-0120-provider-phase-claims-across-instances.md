# ADR-0120: 인스턴스 간 provider 단계 claim

- 상태: 결정(가정)
- 날짜: 2026-11-30
- 이슈: [Issue #795](https://github.com/Neo1228/ATLAS/issues/795)
- 실험: [EXP-129](../../03-experiments/EXP-129-payment-provider-phase-claim-multi-instance.md)
- 관련 결정: [ADR-0107](ADR-0107-multi-instance-shared-state-guards.md), [ADR-0106](ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md)

## 문제

- 원 제목 요지: 결제 provider 단계 동시 실행은 PostgreSQL claim으로 인스턴스 간 차단
- `OwnerLockRegistry`: JVM 내부만 유효
- 현재 payment phase: 짧은 DB transaction에서 `payment_attempt` 잠금, `*_PENDING` 전환, transaction 종료 뒤 PayPal 호출
- 다른 JVM 요청: `CAPTURE_PENDING`을 실행 가능 상태로 읽어 같은 capture 중복 전송
- EXP-118 bootJar 2-instance run: request ID 100개당 capture 호출 110~126건
- 1 instance: 100건
- PayPal 고정 request ID: 금전 효과 흡수, 중복 HTTP 호출과 부하 잔존

## 결정

1. `payment_attempt` 행에 nullable `provider_call_claim_token`, `provider_call_claim_until` 추가(V22)
   - 신규 상태 소유자: 영속 DB
2. `reservePhase` 절차
   - `payment_attempt` 행 `PESSIMISTIC_WRITE` 잠금, `clock_timestamp()` 조회
   - 살아 있는 claim: 현재 결제 상태 반환, provider 호출 0회
   - claim 공백 또는 만료: UUID token과 만료 시각을 같은 짧은 transaction에 저장
3. timeout 설정
   - OAuth token 요청과 PayPal resource 요청: 기존 `atlas.payment.paypal.connect-timeout`, `read-timeout` 사용
   - claim lease = token 1회 + resource 최대 2회, 세 구간 상한 합 + 5초 여유
   - 기본값 connect 2초, read 10초 → lease 41초
   - 신규 설정 키와 환경변수 추가 0건
4. 실행 순서
   - DB transaction commit 뒤 provider HTTP 요청 실행
   - 결과 반영: claim token이 현재 token일 때만 상태 변경과 claim 삭제
   - 만료 뒤 새 owner의 claim 획득: 이전 응답의 상태 덮어쓰기 0건
5. 만료 claim 재획득: 기존 payment recovery 흐름
   - 같은 PayPal request ID와 기존 reconciliation: 네트워크 응답 불명 또는 프로세스 종료 뒤 금전 효과 중복 방지 보조 안전장치
   - 승인 만료 sweep(`resolveExpiredApproval`): claim 생존 동안 해당 attempt를 `VOIDED`로 미종료
     - 이유: 진행 중 `/authorize`의 authorization id 유실 시 나중 void 대상 상실
6. 당시 결정: `OwnerLockRegistry` 역할과 구매자 복귀 경로(현재는 아래 정정 적용)
   - 같은 JVM 경합 감소 효율 장치, correctness는 PostgreSQL claim 의존
   - `completeApproval`: PayPal order GET 조회로 claim 미획득
   - 다른 인스턴스의 claim 보유: `finalizePhase`가 상태 미기록, 현재 상태 반환
   - 조회 호출 중복 가능, 이 ADR은 조회 횟수 단일화 주장 0건

## #1342 정정: 조회와 승인 사이의 실행권, 미승인 종결 근거

결정 6에서는 `completeApproval`을 조회만 하는 경로로 봤지만, 조회 결과가 `APPROVED`이면 승인 POST를 보낸다. 이전 구현은 최종 쓰기에서만 경합을 확인했다.

만료 sweep도 대기 상태를 읽은 뒤 별도 트랜잭션에서 종결하는 경로를 허용했다.

- **실행권:** 복귀, 만료 확인, 일반 대사에서 같은 행 락과 DB 시계로 점유 저장, 커밋 후 사업자 조회
- **결과 반영:** 단계와 요청 ID, 저장한 주문과 토큰의 일치 조건, 낡은 응답의 상태 변경과 다른 토큰 삭제 금지
- **미승인 종결:** 기한 경과 후 현재 점유자의 최신 조회, 주문과 금액 및 통화 일치, 승인·매입 ID 부재, 구매자 대기 상태 확인
- **불명 보존:** 이전 호출 점유 인수, 승인 POST의 `PENDING`, 모호한 하위 리소스의 `UNKNOWN` 유지
- **재시도:** 기존 승인 리소스부터 대조, 안정된 키만을 근거로 한 재승인 금지
- **재고:** `VOIDED`와 `APPLY`는 같은 트랜잭션, 해제는 이후 주문 적용 단계. 원격 재고 점유 뒤 매입 순서 유지

구매자 복귀는 `WAITING_FOR_BUYER`만 재개한다. 이미 실행 중인 `PENDING`의 복구 예산과 유효한 작업 lease(일정 시간 점유권)는 유지한다. 구매자 기한 전에 중단된 외부 호출을 다시 대조할 권한은 현재 작업 lease를 가진 worker에게만 있다. 기한은 애플리케이션에서 기록한다. #1346과 합친 뒤 기한 경과 확인과 작업 재개는 DB 시계를 기준으로 하며, worker의 앱 시각은 후보 분기에만 쓰인다.

[EXP-227](../../03-experiments/EXP-227-approval-reentry.md)에서 후보 B의 두 JVM으로 정착 22건과 장애 5건을 확인했다. A/B 비교와 성능 측정, 실제 기한 경과 시험은 **실행하지 않음**. 혼합 버전에서는 이전 노드가 이 점유를 따르지 않는다. 새 열과 운영 기본값 변경은 없다. 롤백할 때는 기존 점유를 지우기 전에 승인 및 매입 결과를 원장과 대조한다.

## 대안과 절충

| 대안 | 근거 | 결정 |
|---|---|---|
| JVM `OwnerLockRegistry` 유지 | EXP-118 2 instances 100개 operation에 110~126 provider calls | 기각: 다른 JVM 직렬화 불가 |
| DB row lock을 provider HTTP 종료까지 유지 | provider 요청 최대 read timeout 10초 | 기각 |
| DB row lock을 provider HTTP 종료까지 유지(계속) | 장기 transaction의 DB connection·row lock 점유 | 기각 |
| DB row lock을 provider HTTP 종료까지 유지(계속) | AGENTS.md provider network call 경계 충돌 | 기각 |
| Redis distributed lock | PostgreSQL이 payment state 정본과 동시성 제어 제공 | 기각 |
| Redis distributed lock(계속) | ADR-0053 별도 Redis 도입 gate 통과 근거 0건 | 기각 |
| PostgreSQL claim + provider HTTP outside transaction | 짧은 transaction의 claim·상태 저장, provider 호출 외부 실행 | 채택 |
| PostgreSQL claim + provider HTTP outside transaction(계속) | 만료 claim으로 종료 후 복구 | 채택 |

### 정량 비교 (확인한 설정값 기준)

- 전제: 앱 3대, Tomcat 스레드 40, Hikari 기본 풀 10
- 전제: `connection-timeout` 500ms, `lock_timeout` 5초, `statement_timeout` 30초
- 전제: PayPal connect 2초, read 10초
- 시나리오: 같은 결제 시도 중복 요청 2건, 100개 시도, 기대 provider 호출 100건
| 안 | 기대 provider 호출 | DB 연결 점유 | 새 장애 영역 | 판정 |
|---|---|---|---|---|
| JVM `synchronized` | 110~126건(EXP-118 실측, 2대) | 미해당 | 0건 | ✗ 기각 |
| 현재: 행 잠금 + token/expiry claim | 100건 | 산술 추정 1.5~3개 | 0건 | ✓ 채택 |
| provider HTTP 동안 행 잠금 유지 | 100건 | 호출 1건당 최대 10초 연결 1개 | 0건 | ✗ 기각: 동시 결제 10건에서 처리량 상한 |
| 단일 조건부 `UPDATE … RETURNING` | 100건 | 명령 1개 감소 | 0건 | ✗ 보류 |
| `pg_try_advisory_xact_lock` 단독 | 100건 | transaction 종료 시 해제 | 0건 | ✗ 기각 |
| session advisory lock | 100건 | provider 호출 동안 연결 고정 | 0건 | ✗ 기각 |
| Redis `SET NX PX` | 100건 | 현재 안과 동일 | Redis 가용성, DB 상태 fencing | ✗ 기각 |
| Kafka keyed 단일 소비 | 100건 이상(재시도 시) | DB 부담 동일 | broker, consumer 지연 | ✗ 기각 |
- 현재 안의 DB 점유: 측정 전 산술 추정
  - claim transaction 1~2ms 가정: 평균 점유 = 초당 시도 수 × 1.5ms
  - 1,000건/초: 약 1.5개(풀 10의 15%)
  - 2,000건/초: 약 3개(30%)
  - 동시 중복 집중 순간의 피크: 위 값 초과
- provider HTTP 동안 행 잠금 유지의 실패 경로
  - 동시 결제 10건: 풀 10개 전부 잠금, 이후 요청 500ms 뒤 503
- 단일 조건부 `UPDATE … RETURNING` 보류 이유
  - 현재 경로 3개 문장, 상태 술어의 SQL 복제 회피로 Java 가드 유지
  - 이득: 반올림 오차 수준
- `pg_try_advisory_xact_lock` 단독 기각 이유: provider 호출 전 해제, `CAPTURE_PENDING` 배제 불가
- session advisory lock 기각 이유
  - 행 잠금 유지와 같은 풀 고갈
  - PgBouncer transaction 모드에서 상호 배제 실패(EXP-118 S칸)
- Redis `SET NX PX` 기각 이유
  - ADR-0053 gate 미충족
  - 이 claim의 DB 병목 측정 0건
- Kafka keyed 단일 소비 기각 이유: 동기 API 계약 위반, exactly-once 외부 효과 불가
- JVM `synchronized` 실측: EXP-118 2대에서 100개 operation당 110~126 provider calls

## 결과와 위험

- 두 개 이상 JVM의 같은 payment attempt 동시 처리: 살아 있는 claim 동안 provider phase 단일 owner
  - 확인 범위: lock registry 분리 service instance 2개
  - 미재측정: 실제 OS process 2대의 호출 수(EXP-129 한계)
- 중복 요청: 진행 중 상태(`CAPTURE_PENDING` 등) 반환 여지
  - 호출자: 즉시 최종 상태 대신 기존 pending contract 조회
- provider timeout 초과 호출의 claim 만료: 새 owner 재시도로 HTTP 호출 중복 여지
  - 기본 HTTP timeout 기준: 41초 lease, 기존 30초 recovery initial delay
  - 안정된 PayPal request ID: 금전 중복 차단, 중복 호출 수 증가 여지
  - 재측정 조건: configured call limit 내 claim 만료 후 중복
  - 재측정 조건: production 같은 operation provider call 2회 이상 관측
    - 대상: timeout, lease 관계, token call 경계
- rolling upgrade: 이전 jar의 새 claim 열 무시 여지
  - 혼합 배포 구간: 중복 provider 호출 완전 차단 주장 0건
  - 보호: 기존 PayPal idempotency
  - claim 기반 호출 수 보장 시점: 모든 app replica의 새 jar 전환 뒤
- V22: nullable 열과 pair-check constraint만 추가
  - 이전 jar: 새 열 무시
  - rollback: 이전 애플리케이션 jar, 열 제거 0건
- 남은 비대칭: `withOwnerLock`이 `performPhase` 전체를 감쌈
  - 같은 인스턴스 중복 요청: JVM 모니터에서 provider 응답(최대 read timeout 10초)까지 Tomcat 스레드 점유
  - 다른 인스턴스 중복 요청: claim에서 즉시 진행 상태 반환
  - correctness: claim 담당, 이 차이는 지연과 스레드 점유 문제
  - 한 결제 시도 20개 중복의 같은 인스턴스 집중: 스레드 19개 최대 10초 점유
  - 후속 작업: 락 순서(EXP-105 변이 시험) 불변, `withOwnerLock` 범위만 provider 호출 밖으로 축소
  - 재검토: claim 도입 후 같은 인스턴스 중복 5초 내 2회 관측 시
- 승인 대기 worker 동작
  - claim 생존 동안 `resolveExpiredApproval`: pending 반환
  - worker: `waitForBuyer`로 job을 `WAITING_FOR_BUYER`에 유지
  - 다음 poll의 `resumeExpiredApprovalWaits`: deadline 경과로 `PENDING` 재상향
  - claim 만료(최대 41초)까지 1초 간격 claim 재시도
  - 정확성 손상 0건, `waitForBuyer`는 `attempt_count` 미기록
  - 부작용: `claimNextDue(1, …)` 단일 슬롯에서 해당 job이 다른 복구를 잠시 선점
  - 기록 목적: 이 루프의 버그 오진 방지

## 재검토 조건

1. 두 독립 JVM/lock registry, 같은 DB, 같은 operation provider call count 1 초과
   - 조치: claim/lease 경계 재검토
2. provider call 생존 시간 `3 × (connect timeout + read timeout) + 5s` 초과: lease 조정과 timeout 통합시험 추가
   - token exchange에 이 제한 미적용 증거: 같은 조치
3. rolling 배포 old/new 혼합 replica, 중복 호출의 운영비 또는 rate limit 초과
   - 조치: 배포 전 claim-capable version 전체 전환 절차 설계
