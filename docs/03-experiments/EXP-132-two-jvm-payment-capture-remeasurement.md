# EXP-132: JVM 2대 capture 중복 재측정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 상태: ✓ 완료
- 날짜: 2026-11-30
- 관련:
  - [Issue #805](https://github.com/Neo1228/ATLAS/issues/805)
  - [ADR-0120](../02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md), [ADR-0107](../02-decisions/adr/ADR-0107-multi-instance-shared-state-guards.md)
  - [EXP-118](EXP-118-multi-instance-assumption-audit.md), [EXP-129](EXP-129-payment-provider-phase-claim-multi-instance.md)

**결론: BEFORE capture 196건(96/100 ID 중복) → AFTER 100건(ID별 정확히 1건). OS process 2개, 공유 PostgreSQL, bootJar 조건에서 claim 효과 확인. authorize 중복은 범위 밖.**

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 100 operations; SKU stock 120 |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | 100 operations per arm; no rate |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제

- ADR-0120의 provider phase claim(#798): authorize, capture를 claim으로 인스턴스 간 한 번 실행
- EXP-129는 두 `PaymentServiceImpl` 인스턴스를 한 JVM 안에서 띄워 provider 호출 1회를 확인
- 실제 OS process 두 개, 공유 PostgreSQL, bootJar 배포 조건의 호출 수는 미재측정
- EXP-118 P-N2의 유일한 교차 프로세스 수치는 claim 이전 코드에서 100 request ID당 capture 113, 112건
- 두 요청의 도착 순서에 따라 중복이 사라져 재현이 약한 상태

## 측정 조건

### 사전 등록과 가설

| 구분 | 사전 조건 / 예측 | 반증 조건 |
|---|---|---|
| H1 (BEFORE) | revert jar 두 대에 같은 반환 요청을 동시에 보내면 100 ID당 capture 101건 | capture 호출이 100건 이하이면 재현 실패(도착 순서 문제)로 보고 재실행 |
| H2 (AFTER) | claim jar 두 대에서 request ID당 capture 1건, 합계 100건 | 합계가 100이 아니거나, 2건 이상인 ID가 있거나, 최종 상태 위반이 1건 이상이면 실패 |
| H3 (정합성) | 두 arm 모두 결제 `CAPTURED`인데 checkout, 자식 주문이 `PAID`가 아닌 경우 0건 | 1건 이상 |

- H1: `main`에서 #798 코드를 revert한 jar 두 대에 barrier로 동시에 보내면 두 인스턴스가 각자 capture 호출
- H2: 첫 인스턴스가 claim을 쥔 동안 두 번째는 provider 호출 0건

측정은 BEFORE 1회, AFTER 2회(재현 확인), 각 100 operation. 표는 AFTER 두 번째 회차이며 두 회차 모두 capture 100건. 수치는 건수이며 latency는 참고값

### 방법

- 같은 호스트에 PostgreSQL 18.6 컨테이너 1개(`127.0.0.1:18632`)와 Mailpit을 띄우고, bootJar JVM 두 개를 host process로 실행
  - A는 `127.0.0.1:18681`, B는 `127.0.0.1:18682`이며 같은 DB, 같은 JWT 서명 비밀 사용
- PayPal은 loopback counting stub(`127.0.0.1:18699`)만 사용. 실 Sandbox, 외부 네트워크 0건
  - stub 제공 endpoint(결제): create order, order GET, authorize, authorization capture
  - stub 제공 endpoint(보조): OAuth token, BOK ECOS 환율
  - 모든 authorize, capture HTTP 호출을 `PayPal-Request-Id`별로 기록
- stub 지연은 authorize 50 ms, capture 80 ms로 고정. 두 반환 요청이 겹치는 window을 일정하게 만들기 위해서
- `driver.py` 1회 절차:
  - 판매자 1명, SKU 1개(재고 120), 구매자 1명 생성 → 100회 반복
  - 장바구니 담기 → checkout의 `POST /payment`(PayPal create-order)
  - 같은 checkout의 `GET /payment/return?token=...`을 두 스레드가 barrier로 동시에, 하나는 A, 하나는 B로 전송
- capture request ID는 `UUID.nameUUIDFromBytes(attemptId + ":capture")`로 계산해 stub이 기록한 `PayPal-Request-Id`와 정확히 비교. 합계뿐 아니라 ID별 0/1/2건 분포, 기대 ID 밖 호출, 최종 상태를 집계
- 각 arm은 100 operation이 끝난 뒤 5초 정착하고 checkout 100개와 stub `/__stats` 독취. 측정은 호스트 전체 잠금 아래에서 한 arm씩 실행하고, 시작, 끝 load1을 기록
- BEFORE jar는 `git archive HEAD`에 #798 코드 diff의 reverse를 적용해 생성, AFTER jar는 HEAD에서 생성. 저장소 코드는 불변
- 실행: `load-tests/multi-instance/run.sh before`와 `... after`. 준비된 jar를 재사용할 때는 `ATLAS_JAR_BEFORE`, `ATLAS_JAR_AFTER`를 지정

## 결과

n = 100 / BEFORE 1회 / AFTER 2회. 호스트 전체 측정 잠금 아래에서 실행했고 arm 시작, 끝 load1은 12 미만(아래)이며, 표는 AFTER 두 번째 회차

| 지표 | BEFORE(claim revert) | AFTER(#798) |
|---|---|---|
| successful operations | 100 | 100 |
| operation errors | 0 | 0 |
| capture calls total | 196 | 100 |
| calls on expected request IDs | 196 | 100 |
| expected capture request IDs | 100 | 100 |
| IDs with 0 / 1 / ≥2 capture calls | 0 / 4 / 96 | 0 / 100 / 0 |
| max capture calls per ID | 2 | 1 |
| extra capture calls (on expected IDs) | 96 | 0 |
| unexpected capture request IDs | 0 | 0 |
| authorize calls total | 198 | 199 |
| IDs with ≥2 authorize calls | 98 | 99 |
| final-state violations (CAPTURED, PAID 불일치) | 0 | 0 |
| attempts not CAPTURED at settle | 0 | 0 |
| two-return p50 / p95 ms | 196.7 / 265.0 | 191.8 / 255.7 |
| operation p50 / p95 ms | 271.9 / 389.9 | 282.2 / 420.1 |
| elapsed | 59 s | 57 s |
| load1 before / after | 7.67 6.77 6.30 / 9.42 7.51 6.61 | 6.75 7.50 6.80 / 4.95 6.92 6.62 |

### 해석

- **BEFORE 재현.** 100 request ID 중 96개가 capture를 2번 호출 → 합계 196건
  - barrier와 고정 stub 지연으로 두 반환 요청이 겹치는 window을 일정하게 구성
  - 따라서 EXP-118 P-N2의 113, 112건보다 중복이 선명(EXP-118은 도착 순서에 따라 중복 소멸)
  - 4개 ID는 두 요청이 겹치지 않아 1건
- **AFTER 정확히 100건.** 모든 ID가 capture를 정확히 1번 호출, extra, unexpected 호출 0건, 최종 상태 위반 0건
  - 실제 OS process 두 개와 공유 PostgreSQL에서 claim이 capture 중복을 차단함을 확인
  - EXP-129가 한 JVM 안에서 확인한 1회 호출을 배포 형태로 옮긴 결과
- **authorize 호출은 두 arm 모두 약 2배.** AFTER에서도 199건(99개 ID가 2건)
  - `completeApproval`은 `reservePhase`로 claim을 잡지 않고 PayPal GET, authorize를 호출
  - ADR-0120 결정 6: "조회 호출 자체는 중복될 수 있고 ADR은 조회 횟수 단일화를 주장하지 않는다"
  - 같은 `PayPal-Request-Id`라 금전 효과는 멱등으로 흡수되지만, 이 실험의 claim 효과는 capture 호출 수에서만 관측
  - authorize까지 1회로 줄이는 작업은 이 EXP 범위 밖
- **최종 상태 역전은 두 arm 모두 0건.** EXP-118 H2a가 실제 인스턴스에서 재현되지 않았던 것과 일치
  - 이 실험은 호출 수를 세는 correctness 실험이며 latency, throughput 성능 수치는 주장 범위 밖
- 두 arm의 p50/p95 차이는 유의미한 성능 주장 범위 밖
  - AFTER의 두 번째 요청은 claim에서 진행 중 상태를 받지만, capture 1회와 정착 시간이 지배 → 비슷한 분포

## 판단

**#798 claim이 실제 2 JVM, 공유 PostgreSQL에서 capture 중복 0건(196 → 100)을 차단. authorize 중복은 범위 밖.**

## 근거 보강

- **주장/결정**: OS process JVM 2대, 공유 PostgreSQL, bootJar 조건에서 #798 claim이 capture 중복을 196건 → 100건으로 차단, ID별 정확히 1건; authorize 중복(198/199건)은 범위 밖
- **측정 환경/표본**: 호스트 프로세스 JVM 2대(18681/18682), PostgreSQL 18.6 컨테이너 1개(18632), loopback counting stub(authorize 50ms / capture 80ms 고정), BEFORE 1회 / AFTER 2회, arm당 100 operation, 시작 / 끝 load1 기록
- **가정**: barrier와 고정 stub 지연으로 두 반환 요청 겹침 window 일정화; BEFORE 중복은 확률적(EXP-118 113/112건)이라 이번 96/100은 구성 효과, 실제 PayPal 멱등 / 금전 동작은 범위 밖
- **공식/재계산**: capture 호출 ÷ operation = 196 ÷ 100 = 1.96건(BEFORE) → 100 ÷ 100 = 1.00건(AFTER), 중복 ID = 96/100 = 96%; authorize 호출 = 198/199건 ≈ 1.98/1.99건 per operation, p50 271.9/282.2ms는 참고값
- **신뢰도/한계**: measured(100 operation × 3 arm), 호출 계수 correctness 실험이며 latency / throughput 주장 범위 밖; 단일 호스트 / 단일 PG, rolling upgrade / old/new jar 혼합 미시험
- **연결**: 시나리오 / 프로필 정의 [capacity-claim-register](../02-decisions/capacity-claim-register.md), 동시성 / 연결 예산 공식 [capacity-model](../02-decisions/capacity-model.md); ## 한계

- stub은 loopback이며 실제 PayPal Sandbox의 멱등, 금전 동작은 재현 범위 밖. 이 실험은 호출 수와 최종 상태만 세고, 실제 자금 이동은 범위 밖
- BEFORE 1회, AFTER 2회. BEFORE의 중복은 확률적이므로 100건이면 재현 실패로 보고 재실행
  - 이번 BEFORE는 96/100이 중복. AFTER 두 회차는 모두 capture 100건, ID별 1건
- authorize 호출은 claim으로 줄지 않는 경로. ADR-0120 결정 6의 한계대로 `completeApproval`의 GET, authorize 중복 가능성이 있으며, 이 EXP는 그 호출 수를 줄이는 변경 0건
- 두 JVM은 같은 호스트, 같은 PostgreSQL 사용. 네트워크 분리, rolling upgrade, old/new jar 혼합 구간은 범위 밖
- 다른 측정 스택이 함께 도는 동안에는 load1을 기록하고, 12를 넘거나 라벨 스택이 있으면 오염으로 표시해 1회 재실행

## 재현

- 하네스: `load-tests/multi-instance/`의 `run.sh` / `driver.py` / `paypal-stub-counting.py` / `compose.yml` / `README.md`
- jar: 측정 시점 main `06a635fc`의 AFTER, 같은 커밋에 #798 코드 diff를 revert한 BEFORE
- 환경 변수:
  - `ATLAS_CAPTURE_WORK`: 작업 디렉터리
  - `ATLAS_JAR_BEFORE`, `ATLAS_JAR_AFTER`: jar 재사용
  - `N`: 기본 100
  - `SETTLE_MS`: 기본 5000
- 원자료(operation별 JSON)는 저장소 미포함. 위 표의 열과 n, 생성 방법은 이 문서와 하네스 README에 기록
