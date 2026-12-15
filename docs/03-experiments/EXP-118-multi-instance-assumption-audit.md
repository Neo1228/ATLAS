# EXP-118: 다중 인스턴스 가정 전수 조사와 측정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `200/s, 2,000/s`, VU `VU 미해당: 90 burst threads / 100 races`, S/P `-`

- 상태: ✓ 완료
- 가설, 반증 조건, 칸: 각 칸의 첫 계수 전 커밋
- 결과: 인증 주체 한도 초과 재현(H1a, H1b)
- 예약 수정 채택(H1c, H1d, H1f), 진행 중 거절은 대안 a
- 결제 결과 역전 미재현(H2a 반증, V13 없음)
- 만료 sweep 잠금 transaction 범위 전환(H5), G1 수정, V10 rolling 안전(H3c)
- 결정: [ADR-0107](../02-decisions/adr/ADR-0107-multi-instance-shared-state-guards.md), D-186
- 날짜: 2026-11-27
- 관련: [#730](https://github.com/Neo1228/ATLAS/issues/730)
- [distributed-readiness](../02-decisions/distributed-readiness.md), [ADR-0048](../02-decisions/adr/ADR-0048-authentication-attempt-throttling.md)
- [ADR-0053](../02-decisions/adr/ADR-0053-shared-infra-adoption-gates.md), [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md)
- [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [EXP-042](EXP-042-db-concurrency-guard-audit.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 200/s, 2,000/s |
| VU/thread | VU 미해당: 90 burst threads / 100 races |
| duration | 90s / 100s |
| dataset | stock 1,000 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | 재측정 가능성/실행 단위 확인 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제 한 문장

- 전제: app 한 대 가정이 JVM 잠금/메모리 상태/스케줄 작업/시계/배포 순서에 분산
- 기존 기록: `distributed-readiness.md` 9절, ADR-0053 "이 ADR이 답하지 않는 것"에 다중 인스턴스 경합이 측정 항목으로 잔존
- 공백: `CrossInstancePaymentRaceTest`도 한 JVM 안에서만 실행, JVM 잠금의 직렬화 그대로

## 기존 결정과의 관계 (다시 하지 않는 것)

| 문서 | 이미 정한 것 | 이 실험이 더하는 것 |
|---|---|---|
| ADR-0048 | 인증 시도 카운터의 SSOT는 DB이고 다중 인스턴스에서 합산 | 합산은 맞지만 "읽고 판단한 뒤 검증 후 기록" 주체 축의 동시 한도 초과가 계수 대상 |
| ADR-0053 | Redis/외부 락은 측정 전 유보, DB row lock/조건부 UPDATE/멱등성이 최종 방어선 | 다른 JVM 오래된 결제 스냅숏 차단을 2대에서 계수, Redis 후보는 ADR-0053 조건 재대조 |
| ADR-0066 | Redis admission gate는 옵트인이고 정본에서 제외 | 재현 대상 제외(전수 표에만 기재) |
| ADR-0067 | relay 재전송 중복은 `event-id` 헤더 기반 consumer 필터 | 재현 대상 제외 |
| distributed-readiness 2, 3절 | admission cursor 중복 스캔, `Instant.now()` 직접 사용 | 현재 코드 기준 재분류만 |

- TxBacklog(#729, EXP-117)의 F1/F2/F3/G1/C4/E3, AuditGuards(EXP-116) 감사 테이블 가드: 이 실험 범위 밖
- 전수 표의 같은 지점은 소유 문서로 이관

## 코드 읽기 재현 후보 (`origin/main` 57e6ccd7)

1. **인증 주체 한도 초과.**
   - `AuthAttemptLimiterImpl.tryAcquire`(`atlas-account/.../AuthAttemptLimiterImpl.java:56-68`): `activeSubjectFailures` 읽기, 한도(기본 10) 비교만
   - 실패 기록: `recordSubjectFailure`, PBKDF2 검증 뒤 `AccountServiceImpl.login`(`AccountServiceImpl.java:191-209`) 기록
   - 검증 1회 수십 ms(ADR-0048 47.7~58.3 ms), 그 사이 시도는 모두 한도 확인 통과
   - 출처 축: 원자적 upsert(`incrementOriginAttempts`), 출처별 60 유지
   - 인스턴스마다 Tomcat 스레드 40개, 동시 통과 상한은 인스턴스 수 비례
2. **결제 결과 역전.**
   - `CheckoutPaymentServiceImpl.completeApproval`(`CheckoutPaymentServiceImpl.java:185-194`): 계층 스냅숏이 `CAPTURE_PENDING`/`AUTHORIZATION_PENDING`/`UNKNOWN`이면 `applyPaymentResult`(`:379-498`) 전달
   - `applyPaymentResult`: checkout 행 잠금 뒤 현재 상태 미조회, 스냅숏으로 자식 주문·checkout 상태 결정(`:459-476`)
   - 같은 JVM: `OwnerLockRegistry`(`PaymentServiceImpl.java:169`, `:802`)가 다른 스레드 캡처 종료까지 스냅숏 읽기 차단
   - 다른 인스턴스: 차단 불가
   - B가 캡처 중 읽은 `CAPTURE_PENDING`, A가 `PAID` 커밋 뒤 쓰면 `PAYMENT_PENDING` 역전
   - A의 `markOwnerApplied` 호출 상태, 복구 worker 재정합 부재로 읽는 지점(측정 대상)
   - 단일 판매자 주문 경로(`OrderServiceImpl.completePaymentApproval` `:221-231`, `applyPayment` `:417-456`)도 같은 모양
3. **JWT 임시 키.** `AccountJwtConfiguration.java:41-51`은 서명 비밀이 없고 `allow-ephemeral-key=true`이면 프로세스마다 무작위 키 생성. `application.yml` 기본값은 false라 기동 실패, `compose.yaml:41`의 기본값은 true. 이 구성으로 인스턴스를 둘 이상 띄우면 다른 인스턴스가 발급한 토큰의 401 거절로 읽는 지점

```mermaid
flowchart TD
    S["단일 인스턴스 가정: JVM 잠금·메모리 한도·@Scheduled·앱 시계·기동 순서"] --> C1["후보 1 인증 주체 한도: 읽기 → 검증 47.7~58.3 ms → 기록 (한도 10)"]
    S --> C2["후보 2 결제 결과 역전: CAPTURE_PENDING 스냅숏, OwnerLockRegistry JVM-local"]
    S --> C3["후보 3 JWT 임시 키: allow-ephemeral-key=true"]
    C1 --> G1["가드: 조건부 upsert 예약 (JVM-local → shared)"]
    C2 --> G2["가드: 행 잠금 아래 결제 시도 현재 상태 재조회 (shared DB)"]
    C3 --> G3["가드: 서명 비밀 고정 (배포 제약)"]
    G1 --> Q1{"검증 수 > 10?"}
    Q1 -->|"아니오"| R1["중복 소멸: 회차마다 10건 (H1c)"]
    Q1 -->|"예"| X1["중복 잔존 = 반증 (측정 0회)"]
    G2 --> Q2{"다른 인스턴스 역전 ≥ 1?"}
    Q2 -->|"0회"| R2["역전 미재현: 400회 0 (H2a 반증) → V13 미생성"]
    Q2 -->|"1회 이상"| X2["V13 DB 가드 (미생성)"]
    R2 --> D1["잔존 중복: PayPal capture 110~126건 → PayPal-Request-Id 멱등 흡수"]
    G3 --> R3["중복 소멸: 인스턴스 간 토큰 수용 (H4 외 서명 비밀 동일)"]
```

## 가설과 반증 조건 (사전 등록)

| ID | 가설 | 칸 | 반증 조건 |
|---|---|---|---|
| H1a | 현행 코드 1대에서도 동시 오답이 한도 10을 넘겨 검증까지 진행 | A-N1 | 5회 중 2회 이상 통과 수 ≤ 10 |
| H1b | 인스턴스 3대는 1대보다 더 많은 통과(동시 처리 상한은 인스턴스 수에 비례) | A-N1 대 A-N3 | A-N3 통과 수 중앙값 ≤ A-N1 중앙값 |
| H1c | 검증 전 조건부 upsert 예약 시 인스턴스 수 무관, 통과 수 한도 이하 | A-N1-fix, A-N3-fix | 어느 회차든 통과 수 > 10 |
| H2a | 같은 checkout 반환 요청 2개가 다른 인스턴스에 갈 때 결제 `PAID` 미반영 경우 | P-N2 | 모드마다 100회 중 0회 |
| H2b | 인스턴스 1대에서는 같은 조건에서 0회(JVM 잠금의 직렬화) | P-N1 | 100회 중 1회 이상 |
| H2c | 결제 반영을 주문 행 잠금 아래 현재 상태 재조회로 정하면 2대에서도 0회 | P-N2-fix | 100회 중 1회 이상 |
| H3a | V13 DB·old jar(57e6ccd7) 재기동, Flyway 미래 migration 무시, 5xx 0 | R-old | 기동 실패 또는 5xx 1건 이상 |
| H3b | old jar 1대 + new jar 1대 혼재 중 V13 없이는 결제 역전 차단 불가 | R-mix(V13 없음) 대 R-mix(V13) | H2a 미재현 시 실행 생략·V13 미생성, 재현 시 V13 유무별 역전 0 대 1 |
| H3c | V9 jar(16275684) 트래픽 중 V10 jar(57e6ccd7) 적용, 5xx 0 | R-V10 | 3회 중 V10 기동 실패(백필 잠금·`lock_timeout`), V9 재기동 실패, 비 2xx 1건 |
| H4 | 임시 JWT 키로 인스턴스 2대를 띄우면 로그인 뒤 인증 요청의 약 절반이 401 | J-N2 | 401이 0건 |
| H1d | 정상 비밀번호도 검증 전 예약, 15건 동시(한도 10) 중 1건 이상 거절, 현행 0건 | A-ok | 수정 jar 전회 거절 0, 현행 1건 이상 거절, 회차 뒤 카운터 > 0 |
| H1e | 검증 중 `kill -9`: 수정 jar 예약만 잔존(유령), 보낸 수 이하·성공/window 끝에 소멸, 현행 0 | A-crash | 유령 > 보낸 시도, 성공 로그인/window 끝 뒤 잔존, 현행 유령 ≥ 1 |
| H5a | 현행 `ExpirySweepLockRepository`: PgBouncer transaction 뒤 상호 배제 상실/sweep 정지/lock 잔존 | S-pgb-session | 3회 모두 겹침 0, 최장 공백 < 2초, 끝난 뒤 서버에 남은 advisory lock 0 |
| H5b | transaction 범위 lock(이 브랜치): PgBouncer 뒤 겹침/남은 lock/xid 보유 0 | S-pgb-xact | 어느 회차든 겹침 ≥ 1, 남은 lock ≥ 1, xid 보유 표본 ≥ 1, 또는 오류 ≥ 1 |
| H5c | pooler 없이 transaction 범위 lock = session lock의 상호 배제/실행 횟수 | S-direct-session 대 S-direct-xact | xact 칸 겹침 ≥ 1이나 오류 ≥ 1, 또는 실행 횟수가 session 칸의 90% 미만 |
| H1f | 재예약(대안 b) 15건 수용, p99 93→308 ms, 거절 5건 250 ms 재시도 성공 | A-cost/A-ok/A-ok-retry(fix3, fixb) | fixb 15건 미달, p99 증가 > 50 ms, fix3 재시도 성공 < 거절, 검증 > 10 |

판정 규칙(측정 전 고정):

- H5b/H5c 모두 서면, sweep 잠금을 transaction 범위 lock으로 전환
- sizing-envelope 3.4 전제(`options`, prepared statement) 기록
- 하나라도 반증 시 session lock 유지, "transaction pooling 금지"를 배포 제약으로 기록
- H1e 유령 ≤ 검증 중 시도 수, 성공·window 끝 소멸 시 ADR-0048 범위 수용, 아니면 예약 만료 부여
- A칸 수정 jar 저장값 상한 10, 독립 신호는 응답 지연
- 거절 시도는 PBKDF2 생략, 회차 정렬 지연의 최대 간격으로 빠른/느린 묶음 분리
- 느린 묶음 수 = 검증 시도 수
- 현행 jar는 느린 묶음 수와 저장값 차 2 이하일 때만 신호 유효
- 두 번째 신호: 앱 프로세스 CPU 시간
- 같은 주체 90건 재전송, 첫 묶음 − 두 번째 묶음 CPU = 검증 시도 CPU
- 새 주체 10건 CPU ÷ 10 = 검증 수 추정
- 추정 한계: 건조 실행 실제 10에 9.3~16.7
- 현행 jar는 추정이 저장값 ±50% 내일 때만 유효
- 수정 jar는 추정 > 20(한도 2배)이면 H1c 반증

(첫 계수 전 추가, 2026-11-28) 진행 중 예약 거절(H1d) 판정:

- 기준: ADR-0048 순서(추측 방어 > 가용성, 거절은 검증 전 저비용)
- fixb: 회차 15건 수용, 탐침 p99 중앙값 증가 ≤ 50 ms이면 대안 b
- 증가 > 50 ms 또는 15건 미달 시, fix3 재시도가 회차 거절을 모두 풀면 대안 a(수용, 문서화)
- fix3 재시도가 거절을 다 풀지 못하면 a 기각, 다른 대안 측정

## 측정 방법

공통 조건:

- 호스트, PostgreSQL 18.6 컨테이너 1개(라벨 `atlasexp=mia`, `max_connections=300`), JDK 25
- bootJar: 인스턴스마다 Tomcat 40, Hikari 10 기본값, `-Xmx512m`
- proxy: Python 표준 라이브러리 round-robin, 요청마다 다음 인스턴스, 응답에 처리 인스턴스 기재
- 서명 비밀: H4 외 모든 인스턴스 동일
- 계수 run: 호스트 잠금(`measure-lock.sh`) 아래, run마다 `load1` 기록
- 결론 기준: 시간이 아니라 건수

- **A칸(H1).**
  - 회차: 새 이메일 1개에 오답 로그인 90건 barrier 동시 전송
  - 출처: `X-Forwarded-For` 9개에 10건씩, 출처 한도(60) 충돌 방지
  - 예열: 기록 없는 회차 1회 선행, 묶음마다 새 출처 주소
  - 통과 수: 회차 뒤 `auth_subject_bucket`의 주체 값
  - 현행 코드: 통과 시도마다 실패 1 기록(모든 비밀번호 오답)
  - 수정 코드: 통과 시도마다 1 예약
  - 두 코드 모두 "검증까지 간 시도 수"
  - n = 5
- **P칸(H2).**
  - 로컬 PayPal, 환율 stub: OAuth/주문 생성/조회/authorize/capture, `PayPal-Request-Id` 멱등
  - 회차: 장바구니/checkout/결제 제출/구매자 승인, 같은 checkout 두 요청 barrier 동시 전송
  - 모드: `double-return`(반환 GET 2), `return-plus-reconcile`(반환 GET + reconcile POST)
  - 계수: proxy 교대 전송으로 두 요청이 다른 인스턴스로 간 회차만(응답에서 확인)
  - stub 지연: authorize 30 ms ± 20 ms, capture 20 ms ± 20 ms(균등)
  - 복구 worker: 5초 정착 뒤 DB에서 결제 시도/checkout/자식 주문 상태 판독
  - 위반: 결제 `CAPTURED`, checkout/자식 주문 `PAID` 아님
  - n = 100/모드
- **R칸(H3).**
  - H3a/H3b: new jar(이 브랜치, V13) 적용 DB에서 old jar 기동, P칸 happy path 10회
  - R-mix: old jar 1대 + new jar 1대를 proxy 뒤에 두고 P칸 100회
  - H3c(R-V10): 빈 DB `atlas_roll`에 V9 jar 기동, V9까지 적용
  - proxy 두 인스턴스, 기동 전 쪽 건너뜀, `double-return` 40회 중 12초 뒤 V10 jar 기동
  - 트래픽 종료 뒤 V9 jar 재기동, V9 jar에 10회 추가
  - n = 3
- **J칸(H4).**
  - 서명 비밀 없이 `ATLAS_JWT_ALLOW_EPHEMERAL_KEY=true`로 2대 기동
  - 가입/로그인 뒤 인증 GET 20건 proxy 전송, 401 계수
  - n = 3
- **A-ok칸(H1d).**
  - 회차: 새 계정 1개 가입, 이메일 확인, 올바른 비밀번호 로그인 15건 barrier 동시 전송
  - proxy 인스턴스 3대, 출처 15개 분할
  - 성공/거절 수, 회차 뒤 카운터 계수
  - n = 5/jar
- **A-crash칸(H1e).**
  - 인스턴스 1대, window `PT60S`
  - 새 계정 X/Y에 오답 5건씩, 50 ms 뒤 `kill -9`
  - 25 ms 건조 실행에서 예약 1~2건만 잡혀 50 ms로 변경
  - 유령 = 저장값 − 받은 401 수
  - 재기동 뒤 X: 올바른 로그인 뒤 카운터, Y: kill 뒤 62초 대기, 오답 1회 뒤 카운터
  - n = 3/jar
- **S칸(H5).**
  - 현행/이 브랜치 `ExpirySweepLockRepository`, 인스턴스 3개 몫(각 Hikari 10)
  - 같은 workflow에 50~75 ms마다 `runExclusive` 호출
  - sweep 본문: 같은 풀 다른 연결로 `pg_sleep(0.02)`, 행별 transaction 자리
  - 계수: 겹침/건너뜀/오류/최장 공백/advisory lock 수/`pg_stat_activity` xid 보유 idle in transaction
  - pooler: PgBouncer 1.24.1(`pool_mode=transaction`, `default_pool_size=5`, `max_prepared_statements=200`)
  - 30초 × 3회/칸
- **A-cost/A-ok-retry칸(H1f, 첫 계수 전 추가).**
  - `fix3`: 이 브랜치 코드(G1 fencing 포함)
  - `fixb`: `fix3`에 "예약 거절 시 200 ms 뒤 1회 재예약" 추가(저장소 미포함)
  - A-cost: 인스턴스 1대, 새 주체 오답 90건 동시 전송
  - 같은 인스턴스 `/actuator/health` 20 ms 간격 탐침, 묶음 구간 p50/p99/최대·검증 수 계수
  - 예열 1회 뒤 n = 5
  - A-ok는 위와 동일, A-ok-retry는 401 요청 250 ms 뒤 1회 재로그인
  - n = 5/jar, 같은 잠금 안에서 PostgreSQL 새로 생성

시간 예산: 계수 run 합계 90분. 넘으면 우선순위가 낮은 칸(J, R-mix의 V13 없는 칸)부터 범위 밖 결정으로 종료

## 전수 조사 표 (`origin/main` 57e6ccd7)

분류:

- **안전**: 이유가 DB 쪽 장치
- **정합성 결함**: 돈/재고/권한/데이터 불변식 파괴, 멱등 미흡수 외부 부작용
- **성능 저하**: 효율/지표/부하/한도 N배
- 검색: `rg`로 `synchronized|ReentrantLock|Semaphore|ConcurrentHashMap|Atomic*|volatile|@Scheduled|CommandLineRunner|ApplicationRunner|@PostConstruct|@EventListener|Files\.|Instant\.now|clock\.instant` 패턴, `atlas-*/src/main` 전체 호출부 판독
- 줄 번호 37개: 원문 재대조

### JVM 안의 잠금 지점

| 지점 | 무엇을 지키나 | 인스턴스가 여럿이면 | 분류 |
|---|---|---|---|
| `atlas-order/.../OrderServiceImpl.java:55`, `:591`, `OwnerLockRegistry.java:8-33` | 단일 판매자 주문의 결제 제출, 대조, 취소 직렬화 | 다른 JVM 차단 불가, `lockOrder`(`OrderRepository.java:25` PESSIMISTIC_WRITE) 행 잠금, `applyPayment`(`:417-456`)는 잠금 밖 스냅숏 결정 | 정합성 결함(H2) |
| `atlas-payment/.../PaymentServiceImpl.java:169`, `:802`, `PaymentRefundWorkflow.java:266`, `PaymentWebhookProcessor.java:190` | 결제 단계 예약, PayPal 호출, 확정 직렬화 | 결제 행 안전: 예약 잠금(`:520-564`), 확정·요청 id 펜스(`:585-587`), 웹훅 `ON CONFLICT (event_id) DO NOTHING`(`PaymentWebhookEventRepository.java:21`). 남는 지점 동일 `PayPal-Request-Id` 중복 | 성능 저하(외부 호출 중복). 결과 반영은 위 행의 결함 |
| `atlas-admission/.../AdmissionServiceImpl.java:56`, `:239-300` (`synchronized` + 메모리 cursor) | 만료 sweep 한 번에 하나, 다음 tick 위치 | 인스턴스마다 매 초 후보 조회. 판매자 SKU 카운터는 `FOR UPDATE SKIP LOCKED`(`QueueRepository.java:78`), 표 갱신은 상태 조건부 | 성능 저하(distributed-readiness 2절과 같음) |
| `atlas-application/.../RedisStockAdmissionControl.java:215`, `:234` | Redis 시드, 연결 초기화 | 인스턴스 사이는 `SET NX`(`:225`) 담당 | 안전 |
| `atlas-payment/.../CachingExchangeRateProvider.java:50-57` | 환율 단일 비행, 캐시 | 외부 호출 N배(실패 backoff로 상한). 금액은 결제 시도마다 행 잠금 아래 첫 값으로 고정(`PaymentServiceImpl.java:451-461`) | 성능 저하(ADR-0051, 0053이 이미 정함) |
| `atlas-payment/.../PaymentRecoveryServiceImpl.java:36-37`, `:69`; `ScheduledExpiryMetricsWorker.java:73` | 지표 스냅숏, 로그 | 지표, 로그만 | 안전 |

### 메모리 상태·캐시·한도

| 지점 | 용도 | 인스턴스가 여럿이면 | 분류 |
|---|---|---|---|
| `atlas-account/.../AuthAttemptLimiterImpl.java:56-68`, `AccountServiceImpl.java:191-209`, `:298-308` | 인증 주체 한도(로그인, MFA) | DB 합산이지만 읽고 판단한 뒤 검증 후 기록, 동시 한도 초과. 처리 상한은 인스턴스 수 비례 | 정합성 결함(H1) |
| `atlas-account/.../AuthThrottleRepository.java:40-58` | 인증 출처 한도 | 원자적 upsert | 안전 |
| `atlas-application/.../PrecheckStockAdmissionControl.java:36` | 품절 음성 캐시(TTL 1초) | 인스턴스마다 TTL마다 location 1회 추가 읽기, 재입고 뒤 TTL 과거절. 최종 판정은 조건부 갱신 | 성능 저하 |
| `RedisStockAdmissionControl.java:113-114` | fail-open breaker | 인스턴스별 개별 개방 | 성능 저하 |
| `atlas-application/.../LocationCallBulkhead.java:23`, `atlas-payment/.../PayPalCallBulkhead.java:23`, `:28` | 요청 스레드의 외부 호출 동시 상한 | 클러스터 상한 N × 설정값. 스레드 보호 목적은 인스턴스별, 외부 quota는 설정값 = 전체 ÷ N | 성능 저하 |
| `HttpLocationClient.java:33` | location별 RestClient | 설정 수로 한정 | 안전 |
| `SampledFailureLog.java:21`, 각 worker의 `AtomicLong` 로그 간격 | 로그 표본 | 로그량 N배 | 성능 저하 |
| `AccountNotificationWorker.java:38-41`, `DatabaseSignalMetrics.java:44-45`, `LedgerAuditMetrics.java:31-32`, `PayoutRiskMetrics.java:16`, `ReturnInspectionMetrics.java:18`, `PayoutDispatchWorker.java:44` | DB에서 읽은 전체 값 게이지 | 인스턴스마다 같은 전체 값 산출. 대시보드에서 `sum`이면 N배 | 성능 저하(관측) |
| ID 생성(`PaymentConfiguration.java:14`, `UUID.randomUUID`, `uuidv7()`) | 행 id | 프로세스 안 순번 부재 | 안전 |

### 스케줄 작업

| 지점 | 인스턴스 사이 장치 | 분류 |
|---|---|---|
| 주문, checkout 만료 sweep (`ScheduledExpiryMetricsWorker.java:46`, `:51`, `ExpirySweepLockRepository.java:43-63`) | session advisory try-lock, 행마다 잠금 + 상태 재확인 | **조건부.** PgBouncer H5a 겹침 15~24·잔여 lock 1, transaction 락 교체 |
| 결제 복구 claim (`PaymentRecoveryRepository.java:164-200`, `:191`) | `FOR UPDATE SKIP LOCKED`, lease 60초, 펜스(`:510`) | 안전(PayPal 요청 id 멱등 전제) |
| 결제 복구 소진 표시 (`PaymentRecoveryRepository.java:493-508`) | 잠금 없는 조건부 UPDATE를 인스턴스마다 매 초 | 성능 저하 |
| PayPal 웹훅 재시도 (`PayPalWebhookRetryRepository.java:51-100`) | `SKIP LOCKED` + lease 펜스 | 안전 |
| 지급 dispatch (`JdbcPayoutDispatchRepository.java:57-72`, `:66`) | `SKIP LOCKED`, lease 60초, `sender_batch_id` 중복을 원 배치로 채택 | 안전(PayPal 멱등 전제) |
| 인증 메일 outbox (`AccountNotificationRepository.java:41-66`, `:48`) | `SKIP LOCKED`, lease 2분, 완료 펜스 | 안전. SMTP 수락 뒤 완료 전 종료면 lease 뒤 1회 추가 발송(ADR-0102 재검토 신호) |
| 판매자 잔액 마감 (`SettlementBalanceCheckpointRepository.java:37`) | 커서 행 `SKIP LOCKED` | 안전 |
| location 예약, 재입고, checkout 마무리 (`LocationReservationRepository.java:197-215`, `LocationRestockRepository.java:47-60`, `CheckoutFinalizationServiceImpl.java:189-210`) | `SKIP LOCKED` + lease, 마무리는 잠금 없는 조회 후 행 잠금 + 상태 재확인 | 안전(마무리 조회는 N배). location 쓰기 fencing은 EXP-117 G1 |
| 예약 이벤트 relay (`ReservationEventRepository.java:76`, `:96`) | lease + 펜스 전진. lease 만료 뒤 재전송은 `event-id` 헤더 기반 consumer 필터 | 안전(ADR-0067) |
| 원장 점검, DB 신호, 지급 위험, 반품 검수 지표 (`LedgerAuditMetrics.java:40`, `DatabaseSignalMetrics.java:55`, `PayoutRiskMetrics.java:32`, `ReturnInspectionMetrics.java:26`) | 장치 0곳. 모든 인스턴스가 읽기 질의 실행 | 성능 저하(읽기 N배) |
| 인증 카운터, admission tombstone 정리 (`AuthThrottleRepository.java:82-100`, `QueueRepository.java:124-140`) | 정리는 정확성과 무관, tombstone은 `SKIP LOCKED` | 안전 |
| location 서비스 예약 만료 (`atlas-inventory-location/.../InventoryReservationRepository.java:84-88`) | `SKIP LOCKED` + 조건부 전이 | 안전 |

### 시작·세션·시계·파일·배포

| 지점 | 인스턴스가 여럿이면 | 분류 |
|---|---|---|
| 시작 초기화 | `CommandLineRunner`, `ApplicationRunner`, `@PostConstruct`, `@EventListener`, `SmartLifecycle`이 운영 코드에 0곳. 시작 때 쓰기 0건 | 안전 |
| Flyway (`application.yml:67-68`, 설정은 `enabled`뿐) | 모든 인스턴스 기동 migrate, Flyway 잠금 직렬화, 미래 migration 무시(H3a) | 안전 |
| JWT 서명 키 (`AccountJwtConfiguration.java:41-51`, `application.yml:111-113`, `compose.yaml:41`) | 비밀이 없고 임시 키를 허용하면 인스턴스마다 다른 키 | 성능 저하(401로 닫힘, H4) ,  배포 제약 |
| refresh 세션, action token, MFA 챌린지 (`AccountRepository.java:106`, `:276-296`, `:372-385`) | DB 행 잠금 + 조건부 소비 | 안전 |
| HTTP 세션 | `STATELESS` | 안전 |
| 앱 시계 기한: admission `QueueRepository.java:173-175`/`AdmissionServiceImpl.java:240`, 주문 `OrderRepository.java:59`/`OrderServiceImpl.java:408`, location `InventoryReservationService.java:90`/`:183`, 계정 `AccountRepository.java:122`/`:279`, 결제 `PaymentServiceImpl.java:544`/`PaymentRecoveryWorker.java:239`/`PaymentRecoveryRepository.java:459-481` | 시계 차이만큼 이르거나 늦게 만료. 상태는 행 잠금 + 재확인 담당 | 성능 저하 ,  배포 제약(NTP) |
| DB 시계 lease (`PaymentRecoveryRepository.java:186-195`, `PayPalWebhookRetryRepository.java:61`, `JdbcPayoutDispatchRepository.java:63`) | 앱 시계와 무관 | 안전 |
| location workflow lease 앱 시계(`LocationReservationServiceImpl.java:110-112`) | 시계 차이만큼 이른 재claim, 펜스는 lease token. `CLAIMED` 오답(EXP-117 G1) 수정 | 정합성 결함(고침) |
| 로컬 파일 | `Files.*`, `FileOutputStream`, 임시 파일 0곳, CSV는 메모리 판독 | 안전 |
| 종료 (`SchedulingConfiguration.java:61-62`) | scheduler는 진행 작업을 10초 대기. `kill -9`면 lease 만료 뒤 다른 인스턴스의 인수 | 안전 |
| V5~V10 (rolling) | V5/V6 23514, V8 인덱스 잠금, V10 백필·5초 timeout, R-V10 7~9초 기동 | 성능 저하(배포), V10은 측정상 안전 |

## 결과 (2026-11-28)

원자료:

- 회차별 JSON/구동 스크립트/앱 로그: 저장소 미게시
- 수치: 원자료 요약 스크립트 집계
- 계수 run: 호스트 잠금(`measure-lock.sh`) 아래 실행, 잠금 없는 첫 1부는 오염으로 별도 기재
- bootJar: 현행 `57e6ccd7`, 수정 `fix2`(인증 예약/결제 재조회/sweep 잠금/G1 수정 전), H1f `fix3`(G1 포함)

### 판정 요약

| ID | 결과 | 판정 |
|---|---|---|
| H1a | 인스턴스 1대에서 검증까지 간 오답 40~48건(한도 10), 5/5회 초과 | ✓ 섬 |
| H1b | 3대 중앙값 90 > 1대 중앙값 47 | ✓ 섬 |
| H1c | 수정 jar 1대, 3대 모두 회차마다 10건, CPU 추정 4.1~18.3(반증 문턱 20) | ✓ 섬 |
| H1d | 올바른 로그인 15건 동시: 수정 jar 회차마다 5건 거절, 현행 0건, 회차 뒤 카운터 모두 0 | ✓ 섬 |
| H1e | 검증 중 `kill -9`: 수정 jar 유령 5, 5(보낸 수 이하), 성공과 window 끝에 소멸. 현행 0 | ✓ 섬 |
| H1f | 재예약(대안 b) 15건 수용, p99 93→308 ms, 거절 5건 250 ms 재시도 성공 | ✓ 섬, 대안 a 채택 |
| H2a | 두 요청이 다른 인스턴스로 간 200회(모드마다 100)에서 역전 0 | ✗ 반증 |
| H2b | 인스턴스 1대 200회에서 역전 0 | ✓ 섬 |
| H2c | 수정 jar 2대 200회에서 역전 0. 현행도 0이라 이 칸은 수정 효과 판별 불가 | ✓ 섬 |
| H3a, H3b | H2a가 재현되지 않아 사전 등록대로 R-old, R-mix 실행 제외(설계상 제외: H2a 반증). V13 미생성 | ✓ 결정 |
| H3c | V10 rolling 3회 모두 기동, 재기동 성공, 오류 0, 역전 0 | ✓ 섬 |
| H4 | 임시 키 2대에서 인증 GET 20건 중 401 7, 7, 14 | ✓ 섬 |
| H5a, H5b, H5c | session 15~24·lock 1, transaction 전 항목 0, 직접 99.8~102.1% | ✓ 셋 다 섬 |

### 잠금 아래 계수: 1부(A, A-ok, P, J)

잠금 `mia-c`, 01:57:53~02:04:51. 시작 때 다른 에이전트의 라벨 컨테이너 0개, 칸 시작 때 load1 2.9~9.4(이 실험의 앱 인스턴스와 하네스 자신의 부하)

| 칸 | n | 결과 | 판정 |
|---|---|---|---|
| A-N1-base(H1a) | 5 | 검증까지 간 시도 47, 44, 40, 47, 48(중앙 47). 응답은 모두 401 | ✓ H1a 섬 |
| A-N3-base(H1b) | 5 | 90, 90, 90, 90, 89(중앙 90). 5회차에 503 1건 | ✓ H1b 섬 |
| A-N1-fix(H1c) | 5 | 저장값 10, 10, 10, 10, 10. CPU 추정 9.1, 11.2, 12.2, 11.0, 9.9 | ✓ H1c 섬 |
| A-N3-fix(H1c) | 5 | 저장값 10, 10, 10, 10, 10. CPU 추정 4.1, 11.7, 4.7, 15.0, 18.3 | ✓ H1c 섬 |
| A-ok-base(H1d) | 5 | 회차마다 성공 15, 거절 0, 회차 뒤 카운터 0 | ✓ H1d 섬 |
| A-ok-fix(H1d) | 5 | 성공 10/거절 5, 응답 최대 79~117 ms, p50 235/204/134/109/145 | ✓ H1d 섬 |
| P-N1-base(H2b) | 100 × 2모드 | `double-return`, `return-plus-reconcile` 모두 역전 0, 오류 0, 최종 `PAID·PAID·CAPTURED` 100 | ✓ H2b 섬 |
| P-N2-base(H2a) | 100 × 2모드 | 다른 인스턴스 100/100, 역전 0/0, 오류 0. capture 113/112, 요청 id 100 | ✗ H2a 반증 |
| P-N2-fix(H2c) | 100 × 2모드 | 다른 인스턴스 100/100, 역전 0/0, 오류 0. capture 126/110, 요청 id 100 | ✓ H2c 섬 |
| J-N2-ephemeral(H4) | 3 | 401 7/7/14건, 모두 비로그인 인스턴스. 로그인 인스턴스 요청은 인증 통과(404) | ✓ H4 섬 |

1부 추가 값:

- A-ok-fix 거절 응답 최대: 79/117/99/66/98 ms

A칸 독립 신호:

- CPU: 현행 jar 추정 89~110%(A-N1-base 41.8~46.1 대 40~48, A-N3-base 84.4~99.0 대 89~90), 유효
- 수정 jar 추정 20 이하, H1c 반증 조건 미충족
- 지연 간격: 현행 jar 차 −15~42(A-N1-base)/−5~−1(A-N3-base), 2 초과 회차 존재, 미사용

P칸 해석:

- 다른 인스턴스 400회(현행 200/수정 200)에서 결제 결과 역전 0
- 역전 조건: B가 A capture 중 `CAPTURE_PENDING` 읽기, A `PAID` 커밋 뒤 쓰기. stub 지연(capture 20 ± 20 ms)에서 순서 미출현
- 고정 순서 PostgreSQL 시험 2개(`staleApprovalSnapshotFromAnotherInstanceDoesNotUndoAPaid*`): 재조회 제거 시 `PAYMENT_PENDING` 실패, 포함 시 통과
- 재조회 수정 유지(스키마 변경 없음, 행 잠금 아래 읽기 1회), V13 DB 가드 미생성
- JVM 사이 중복 PayPal capture(요청 id 100개에 110~126건): `PayPal-Request-Id` 멱등 흡수, 1대 100건

실제 인스턴스 3대 캡처(#734, 같은 이메일에 오답 90건 동시):

| 수정 전 `44044a29` | 수정 후 `f00412d3` |
|---|---|
| ![auth-bucket-old](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-734/auth-bucket-old.png) | ![auth-bucket-new](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-734/auth-bucket-new.png) |

도구·한계:

- psql로 `auth_subject_bucket.failures`(검증까지 간 시도 수) 표 확인, nginx 뒤 app 3대(`172.30.0.8/.9/.11`)
- window: 새 이메일 1개에 오답 90건 barrier 동시 전송
- 수정 전 2/19/76/89(한도 10 초과), 수정 뒤 1/10 정지
- 한계: 노트북 1대·1회차
- 회차별 정본: 1대 40~48/3대 89~90/수정 10

### H1f: 진행 중 예약 거절의 대안 비교

- 잠금 `mia-d`, 02:12:45~02:14:22, 다른 에이전트 라벨 컨테이너 0개, load1 3.0~4.8
- PostgreSQL: 이 잠금 안에서 새로 생성
- `fix3`: 이 브랜치 코드
- `fixb`: `fix3`에 "예약 거절 시 200 ms 뒤 1회 재예약" 추가(저장소 미포함)

| 칸 | n | 결과 |
|---|---|---|
| A-cost-N1-fix3 | 5 | 검증 10×5, 묶음 252/263/205/261/231 ms, p99 중앙 93 |
| A-cost-N1-fixb | 5 | 검증 10×5, 묶음 601/572/554/585/622 ms, p99 중앙 308 |
| A-ok-N3-fix3 | 5 | 회차마다 성공 10, 거절 5, 회차 뒤 카운터 0 |
| A-ok-retry-N3-fix3 | 5 | 처음 성공 10, 거절 5. 250 ms 뒤 재시도 5/5/5/5/5건 성공, 카운터 0 |
| A-ok-N3-fixb | 5 | 회차마다 성공 15, 거절 0, 회차 뒤 카운터 0 |

H1f 추가 값:

- A-cost-N1-fix3 p50 90/24/36/78/65 ms, p99 93/120/56/86/100 ms
- A-cost-N1-fixb p50 4/3/4/4/3 ms, p99 399/299/308/381/294 ms

- 탐침: 묶음 첫 요청~마지막 응답 구간만 계수, 묶음마다 3~7개
- p99: 해당 묶음의 사실상 최댓값
- `fixb`: 중앙값 하락, 꼬리 증가(거절 80건 200 ms 지연), 묶음 종료까지 2.3배
- 거절된 오답도 200 ms 대기 뒤 재거절

판정:

- 반증 조건 4개 모두 미출현
- `fixb` 전회 15건 성공, p99 중앙값 +215 ms(> 50 ms)
- `fix3` 재시도가 거절 5건 해소, 전 칸 검증 10
- 결론: ✓ H1f, 대안 b 미채택, 대안 a 채택
- 동작: 한도만큼 동시 검증 중일 때만 다음 올바른 로그인 401, 검증 성공 시 카운터 삭제로 다음 통과
- 오답 예약은 성공 전까지 잔존, 한도만큼 오답 축적 중 재예약도 거절(코드상, 미계수)
- 대안 b 구제 범위: 올바른 로그인만 몰린 경우
- ADR-0048 순서(추측 방어 > 가용성, 검증 전 저비용 거절) 부합
- 고정 시험: `correctLoginRefusedOnlyBecauseOthersAreStillBeingVerifiedSucceedsOnceTheyFinish`(변이 2개 실패)

### 잠금 아래 계수: 2부(A-crash, R-V10, S)

- 잠금 `mia-b`, 01:20:14~01:36:36, 다른 에이전트 라벨 컨테이너(`exp117c4` 5개), load1 2.7~8.8
- 판정: 건수·불변식(유령 수/겹침/남은 lock/오류)
- 시간 값(최장 공백): 맥락용

| 칸 | n | 결과 | 판정 |
|---|---|---|---|
| A-crash, 현행 jar(H1e) | 3 | X/Y 5건, 401/저장값/유령 0. X 로그인 200, Y 60초 뒤 오답 1회 | ✓ H1e 섬 |
| A-crash, 수정 jar(H1e) | 3 | 401 0, 저장값 5/5, 유령 5/5, X 로그인 200 카운터 0, Y 60초 뒤 오답 1회 카운터 1 | ✓ H1e 섬, 판정 규칙대로 예약 만료 미부여 |
| R-V10(H3c) | 3 | V10 8/9/7초, 오류 0, Flyway 1~10, 트래픽 40회(타 8/6/6), 역전 0 | ✓ H3c 섬 |
| S-pgb-session(H5a) | 3 | 실행 273/362/435, 겹침 15/19/24, 공백 6469/1783/2472 ms | ✓ H5a 섬(현행 session lock은 transaction pooling 뒤에서 안전하지 않음) |
| S-pgb-xact(H5b) | 3 | 실행 612/607/627, 겹침 0, idle 156/150/154, 공백 314/209/206 ms | ✓ H5b 섬 |
| S-direct-session 대 S-direct-xact(H5c) | 3 + 3 | 실행 617/619/619 대 630/619/619, 겹침/오류/lock 0, xact 99.8~102.1% | ✓ H5c 섬 |

- H5b/H5c 성립, 만료 sweep 잠금을 transaction 범위 lock으로 전환(`ExpirySweepLockRepository`)
- sizing-envelope 3.4 transaction mode 전제 3개(advisory lock/시작 매개변수 `options`/prepared statement) 기록

### G1: lease 상실 location claim

- 출처: EXP-117 G1 담당(TxBacklog), 실제 `LocationReservationServiceImpl` 2개(coordinator A/B)
- 구성: 같은 order PostgreSQL/가변 시계/MockWebServer location 모형
- 범위: 13가지 끼어들기, 전체 하네스 3회, 회당 2개 불일치(EXP-117 "12경우 중 2경우"를 13개로 정정)
- 인계 시험 3건: 수정 전 1건 실패, 수정 뒤 2회 0건 실패, 변이 1건 실패
- 수치 출처: 하위 에이전트 실행·보고, local-only
- 기준: `origin/main` 57e6ccd7

| 끼어들기 | 결과 | 판정 |
|---|---|---|
| I6: A 마지막 위치 claim 원격 적용, 응답 지연 중 B 취소·두 위치 restore | A의 `updateLocation`, `finishWorkflow`는 lease token이 없어 0행인데 결과를 버리고 `CLAIMED`를 답변. 호출자 `claimBeforeCapture`는 `CLAIMED`면 매입 | 결함: 매입된 돈 + 풀린 재고 |
| I3: `INSUFFICIENT_STOCK`로 실패한 키의 예약 요청이 늦게 도착 | 위치에 고아 예약 1개, 위치 TTL(기본 2분) 뒤 0개. 재고 보존 위반 0 | 미채택(아래) |
| 나머지 11개(I0, I1, I2, I4, I5, I6b, I7, I8, I9, I10a, I10b) | 고아 0, 매달림 0, 보존 위반 0. I10b는 `NEEDS_REVIEW`로 운영자 노출 | 이상 0건 |

- `finish()`: lease 펜스 결과 반환
- `claim()`: `CLAIMED` 기록 시에만 `CLAIMED` 답변, 미기록 시 workflow 재조회·취소, 종결 `REJECTED`, 그 밖 `PENDING`
- 기존 lease token이 펜스, 새 열·토큰 불필요
- 회귀 시험: 별도 클래스(574줄) 대신 `LocationReservationServiceIntegrationTest` MockWebServer 2대와 지연 응답으로 재현(35줄)
- 아래 표: 이 브랜치 직접 실행

| 실행 | 코드 | 결과 |
|---|---|---|
| 고치기 전 | 이 브랜치 + `claim()` 원래 코드 | 1/1 실패: `expected: "REJECTED" but was: "CLAIMED"` |
| 고친 뒤 | 이 브랜치 | `LocationReservationServiceIntegrationTest` 19/19, `LocationFaultConvergenceIntegrationTest` 9/9, `RemoteReservationCheckoutIntegrationTest` 16/16 |
| 변이 | 펜스 결과 무시(`if (false & !finish(...))`) | 1/1 실패, 같은 메시지 |

I3 미채택 이유:

- 위치 TTL 2분 내 예약 삭제, 재고 보존
- order 수정(실패 키 취소/tombstone): 품절 실패마다 위치 호출 1 증가
- 재검토 조건:
  - `inventory.reservation-ttl` > 2분 또는 위치 만료 worker 중지·지연
  - 운영에서 `FAILED` workflow 키의 위치 `RESERVED` 행 발견
  - 품절 시 위치 요청 대기가 coordinator read timeout 초과
  - 위치 서비스가 `INSUFFICIENT_STOCK` 키를 롤백 대신 tombstone으로 잔존

### PgBouncer 기능 확인 (계수 칸 밖, H5 판정 보조)

PgBouncer 1.24.1(`edoburu/pgbouncer:v1.24.1-p0`), `pool_mode=transaction`, `default_pool_size=5`, PostgreSQL 18.6. 한 번씩 실행한 기능 확인이라 건수 판정에는 미사용

| 확인 | 결과 |
|---|---|
| 기본 `ATLAS_DB_URL`과 같은 시작 매개변수(`options=-c statement_timeout=30000 -c lock_timeout=5000`)로 연결 | `FATAL: unsupported startup parameter in options: statement_timeout`, 연결 거절 |
| `track_extra_parameters = statement_timeout, idle_in_transaction_session_timeout, lock_timeout` + 같은 `options` | 연결됨, 세 값 모두 `SHOW` 0(적용되지 않음), 2회 동일 |
| `options` 없이 + `ALTER ROLE atlas IN DATABASE atlas SET` 세 값 | `SHOW` 30s, 5s, 1min(적용됨) |
| 직접 연결(pooler 없음) + `options` | `SHOW statement_timeout` 30s |
| S칸 probe, `max_prepared_statements=0`, 4초 | 오류 68건: `prepared statement "S_1" does not exist`(SQLSTATE 26000) |
| S칸 probe, `max_prepared_statements=200`, 4초 | 오류 0건 |

### 변이 시험과 현행 코드 실행

변이마다 소스를 고쳐 해당 시험만 돌리고 파일을 바이트 그대로 복원(rollback 확인 9/9, 현행 코드 실행 포함). PostgreSQL 18.6 Testcontainers

| 변이 | 시험 | 결과 |
|---|---|---|
| 예약 SQL `failures < ?` → `<= ?` | `attemptsStillBeingVerifiedCannotPassTheSubjectLimitTogether` | 실패: expected 3 but was 4 |
| 출처 거절 뒤 예약 반환 제거 | `attemptRejectedByItsOriginDoesNotSpendTheSubjectLimit` | 실패: expected 1 but was 2 |
| 성공 뒤 카운터 삭제(`resetSubject`) 제거 | `correctPasswordsVerifiedAlongsideAWrongOneDoNotLockTheSubject` | 실패: 저장값 3(≤ 1 기대) |
| 주문 경로 재조회 제거 | `staleApprovalSnapshotFromAnotherInstanceDoesNotUndoAPaidCampaignOrder` | 실패: expected PAID but was PAYMENT_PENDING |
| checkout 경로 재조회 제거 | `staleApprovalSnapshotFromAnotherInstanceDoesNotUndoAPaidCheckout` | 실패: expected PAID but was PAYMENT_PENDING |
| claim이 펜스 결과 무시 | `claimWhoseLeaseWasTakenByACancellationIsNotReportedAsClaimed` | 실패: expected REJECTED but was CLAIMED |
| sweep 락을 잡은 직후 commit(락이 sweep 전에 풀림) | `concurrentSweepOfTheSameWorkflowIsSkippedWhileAnotherRunsOutsideAnyTransaction` | 실패: 빈 Optional 기대, 2 |
| sweep 락 연결을 autocommit 설정 | `JdbcExpirySweepLockRepositoryTest` 2개 | 실패 2/2(rollback이 25P01로 실패). 상호 배제 변이로는 위 행 사용 |
| 예약 SQL `failures < ?` → `<= ?` | `correctLoginRefusedOnlyBecauseOthersAreStillBeingVerifiedSucceedsOnceTheyFinish`(H1f 선택 a의 시험) | 실패: 거절을 기대했으나 통과 |
| 로그인 성공 뒤 `resetSubject` 제거 | 같은 시험 | 실패: expected 0 but was 1 |

현행 `origin/main` 인증 코드(4개 파일)에서 `AuthAttemptLimiterIntegrationTest` 11개 중 3개 실패:

- `attemptsStillBeingVerifiedCannotPassTheSubjectLimitTogether`: expected 3, was 8
- `attemptRejectedByItsOriginDoesNotSpendTheSubjectLimit`: expected 1, was 0, 현행 예약 경로 실행 0건
- `everyScopeIsStoredWithinTheBucketConstraints`: 현행은 검증 전 주체 행 미생성
- 성공 경로 `correctPasswordsVerifiedAlongsideAWrongOneDoNotLockTheSubject`: 현행도 통과
- 원인: 현행 올바른 시도는 칸 미사용, 성공 경로 무손상. 시험은 예약 수정의 성공 경로 보호

- 결제 재조회 시험 2개: 이 브랜치 `PaymentWorkflowCrashWindowIntegrationTest` 5/5(캠페인 주문 경로 첫 실행)
- sweep 잠금 변경 뒤 통과: `BuyerFlowIntegrationTest` 50, `ScheduledExpiryMultiInstanceIntegrationTest` 3(컨텍스트 2개, 만료 1회 확인)
- `SellerCouponRedemptionIntegrationTest` 7, `ScheduledExpiryMetricsWorkerTest` 4, `JdbcExpirySweepLockRepositoryTest` 2

### 오염된 첫 1부 실행 (잠금 없이, 판정에 쓰지 않음)

- 01:12:17~01:20:13, 1부 잠금 없이 실행
- 원인: 잠금 대기 반복문 종료 뒤 구동 스크립트 계속, 이후 잠금 미보유 시 중지로 수정
- 당시 다른 에이전트 잠금(`exp117h10`) window, 컨테이너 존재, load1 6.8~12.4
- 건수 방향은 위 재실행과 같지만 판정에는 재실행 값만 사용
- 같은 window의 다른 에이전트 측정 오염 가능성 통보

| 칸 | 오염된 실행의 결과 |
|---|---|
| A-N1-base | 44, 45, 48, 48, 46 |
| A-N3-base | 84, 88, 87, 89, 90, 503 6, 2, 3, 1, 0건 |
| A-N1-fix, A-N3-fix | 회차마다 10. CPU 추정 8.9~11.5(1대), 5.5~16.7(3대) |
| A-ok | 현행 성공 15, 거절 0, 수정 성공 10, 거절 5(거절 응답 최대 110~173 ms), 카운터 0 |
| P-N1-base, P-N2-base, P-N2-fix | 모드마다 100회 중 역전 0 |
| J-N2 | 401 7/7/14, 확정 표와 같은 회차의 동일 실행 값. 오염 window과 재실행 방향이 같아 양쪽 기재 |

## 2026-12-03 2 JVM pause 실험

- 스택: hot SKU compose, app 2대, `GATE=off`, generator 2대, 200/s, 90초, stock 1,000
- 15초 뒤 app-1을 `docker pause`로 40초 정지(lease 30초 초과), 이후 unpause
- 결과: 199.6/s, dropped 0, p95 780.7ms, p99 1,099.7ms, teardown invariant true
- workflow 18,002건: RESERVED 1,000, FAILED 17,002, nonterminal 0, attempt_count 2 이상 5건
- location reservation 1,000건은 TTL EXPIRED로 stock available 1,000 복귀. RESERVED workflow는 남아 claim 시 거절 대상
- 해석: lease 만료 뒤 다른 인스턴스 recovery가 reclaim·replay했고(`attempt_count` 2), fenced 쓰기로 옛 owner의 DB 갱신은 무시. 원격 TTL이 재고를 회수
- advisory lock: `JdbcExpirySweepLockRepositoryTest`의 동시 sweep skip 시험이 실제 PostgreSQL에서 통과. 다중 인스턴스 skip 비율 계측은 미실시
- 한계: 1회, `GATE=off`, clock skew 주입 없음, pause 중 요청은 read timeout으로 실패

### 2026-12-03 2 JVM pause 고부하 (오염)

- app 2대, `GATE=off`, generator 2대(각 2 CPU), 2,000/s, 100초, 측정 시작 10초 뒤 app-1을 40초 pause
- 결과: 159.8/s, dropped 179,022, p95/p99 60,000ms, 앱 CPU 최대 255%, 주문 DB 최대 119%, Hikari pending 29
- 정착 시점 location stock: available 16, reserved 984, capacityConserved true, notOversold true
- workflow: RESERVED 1,918, FAILED 16,649, nonterminal 0 — RESERVED가 stock 1,000보다 큰 이유는 일부 원격 reservation이 TTL로 풀렸는데 order workflow는 RESERVED로 남기 때문. 초과 판매가 아니라 만료 reservation의 claim 거절 대상
- 끝 load1 18.48로 오염 — 정본은 아니고 고부하 방향 기록
- 하네스 invariant 수정: `notOversold`는 location stock만 판정하고, `workflowReservedWithinCapacity`를 별도 기록. `invariant_ok`에서 k6 누적 201과 stock 비교를 제거
- 수정 후 재판정: location available 82, reserved 918, capacityConserved true이므로 `invariant_ok` true. 누적 201 1,814와 RESERVED 1,918은 판정 제외
- 비교 표: ![exp118-pause](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-983/exp118-pause.png)
  - PNG sha256 `cd87010163b18f3f69b68191f4d4096641afd3f5dd997158244b75fb0bd9184b`, HTML sha256 `67a4a810564eafc8c3c16589ab085027922f81f96b203ddeb0d5e25cc1949564`

### 2026-12-03 3 인스턴스 advisory lock 실측

- app 3대, `GATE=off`, 20/s, 20초. 만료 sweep은 workflow별 1초 간격
- 각 인스턴스 actuator에서 `atlas.expiry.sweep.lock{result}` scrape
- acquired 324/319/314, skipped 10/17/23. skip 비율 3.0/5.1/6.8%, 합계 50/1,007 ≈ 5.0%
- workflow별 `atlas.expiry.sweep.runs`는 인스턴스당 167~170으로 세 인스턴스 모두 sweep을 실행
- 해석: sweep이 짧아 대부분 tick이 비경합. advisory lock은 겹칠 때 중복 실행을 막고, 매 tick 직렬화 배제
- 계측: `ExpirySweepLockRepository`의 LongAdder를 application `MeterBinder`가 gauge로 노출
- 표: ![exp118-sweep](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-984/sweep3.png)
  - PNG sha256 `54b501c251282aaea15ef36878ee99d2845c5c7d83a0f985357e55a5ed81e948`, HTML sha256 `202a475e4bad7af9066b832cd14e4cdab87495ba362c5d26c9e922cc9890929f`
- 한계: 시작 load1 9.02, 1회 snapshot, counter는 프로세스 로컬

## 검증 상태

- 인증 동시 한도(A): `측정` — 1대 5/5회 초과, 3대 중앙값 90 대 1대 47
- 결제 역전(P): `측정` — 모드마다 100회, 역전 0, H2a 반증
- rolling 및 혼재 배포: `설계상 제외` — H2a 반증으로 R-old, R-mix 사전 등록 조건 제외, H3c는 측정
- 2 JVM pause, 3 인스턴스 sweep: `측정` — 199.6/s, dropped 0, skip 5.0%
- 고부하 오염 run: `측정`(정본 제외) — 159.8/s, load1 18.48
