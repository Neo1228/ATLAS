# EXP-186: saga crash 경계 전수 열거

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `N/A(요청률 개념 0건, 상태 공간 열거)`, VU `1 thread(결정적 재생)`, S/P `S0/P0`

- 상태: ✓ 완료(테스트 수준 전수 열거). 실스택 `kill -9`와 대안 비교 H3은 이 PR에서 실행 0건, `범위 밖 결정` 표에 재검토 조건 기록
- 날짜: 2026-12-10
- 관련:
  - [#1236](https://github.com/Neo1228/ATLAS/issues/1236)
  - [ADR-0038](../02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md), [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md), [ADR-0064](../02-decisions/adr/ADR-0064-order-inventory-just-in-time-lease-claims.md)
  - [EXP-064](EXP-064-location-fault-convergence.md), [EXP-065](EXP-065-claim-cancel-race.md), [EXP-066](EXP-066-db-outage-convergence.md), [EXP-070](EXP-070-real-stack-fault-injection.md), [EXP-177](EXP-177-split-location-remote-e2e.md), [EXP-182](EXP-182-post-shipment-split-location-return-e2e.md)
  - 기존 테스트 `PaymentWorkflowCrashWindowIntegrationTest`(3 case)

## 문제

- checkout, 결제, 예약, 환불, 재입고 saga는 단계마다 DB commit과 외부 호출(PayPal, location)이 교대로 나타남
  - 프로세스가 어느 경계에서 죽어도 durable intent와 안정 request ID, lease 만료, worker 재시도로 수렴한다는 주장은 ADR-0038/0060이 설계로 제시
- 증거는 점 3개와 확률 혼합
  - `PaymentWorkflowCrashWindowIntegrationTest`: provider 호출 전, capture 저장 후 owner 적용 전, 환불 응답 유실
  - EXP-064/065/066: 요청 유실, 응답 유실, claim과 cancel 경쟁, DB 장애를 확률적으로 섞은 수렴
- 경계가 총 몇 개인지 센 기록 0건. "모든 경계에서 수렴"은 미검증 주장이며, 3개 점이 전체의 몇 %인지도 불명
- 한 문장 문제: 이 saga들의 durable 경계를 코드에서 빠짐없이 뽑아 각 경계에서 죽는 실행을 재생했을 때 전부 불변식을 지키며 종료 상태로 수렴하는가

### 사전 등록 시점에 알고 있던 것

- 위 기존 테스트와 EXP 본문, ADR 두 건의 설계 서술
- 경계 수, 경계별 복구 주체의 코드 독해 결과(아래 정적 표). 측정(열거 실행) 0건
- 이 저장소의 test classpath에 `datasource-proxy`(`net.ttddyy:datasource-proxy:1.10.1`)가 이미 존재(`SlowQueryDataSourceConfiguration`이 main에서 사용)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0: 부하 없는 결정적 재생. crash 열거는 처리량이 아니라 상태 공간 실험 |
| rate | - (요청률 개념 0건, crash 지점마다 시나리오 1건 단독 실행) |
| VU/thread | 1 thread, 시나리오는 한 스레드에서 순차 재생(동시성 비교는 [EXP-065](EXP-065-claim-cancel-race.md) 범위) |
| duration | 지점당 수백 ms, 전체 수십 분 이내를 예산으로 설정 |
| dataset | 지점마다 새 seller 1, SKU 1, 수량 1, order 1(location 모델은 지점마다 새 SKU) |
| 공식 | 경계 수 `N = 시나리오별 commit 수 + 외부 호출 수`, 실행 수 `= 2N`(앞/뒤), 2회 crash 표본은 시드 고정 무작위 |
| 판정 | 아래 `판정 규칙`. 시간 값은 맥락용, 결론은 상태와 건수 |
| 한계 | 단일 JVM과 단일 PostgreSQL 18.6, 단일 인스턴스. 다중 인스턴스 경쟁은 [EXP-118](EXP-118-multi-instance-assumption-audit.md) 범위 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## crash 모델

- crash의 정의: 프로세스가 임의 시점에 즉사(`kill -9`)
  - 남는 것: commit된 PostgreSQL 행, provider와 location 쪽에 이미 반영된 효과
  - 사라지는 것: 스레드 스택, 미commit transaction, JVM 메모리(소유자 잠금, token 캐시)
- 상태 공간 축소: durable 상태 관점에서 같은 결과를 만드는 지점은 하나의 동치류
  - DB 경계 앞: 해당 commit 이전 상태(미commit 작업은 롤백). 질의 중간 crash와 동치
  - DB 경계 뒤: commit 완료 직후 상태. commit 응답이 클라이언트에 도달하기 전 crash와 동치
  - 외부 호출 앞: 요청 미도달과 요청 유실이 동치(상대 쪽 효과 0건)
  - 외부 호출 뒤: 상대가 처리했고 응답을 저장하기 전. 응답 유실, 응답 수신 후 저장 전 crash가 동치
- 재현하는 장치(test scope 한정, production 코드 훅 0건)
  - DB 경계: `ProxyDataSourceBuilder`의 method listener로 `Connection.commit`, query listener로 auto-commit 쓰기 질의(JdbcTemplate 단건 UPDATE/INSERT)를 가로챔
  - 외부 경계: `PaymentProvider`, `LocationClient` bean을 `BeanPostProcessor`가 JDK proxy로 감싸 호출 앞뒤를 가로챔
  - crash 신호: `Error` 하위 예외(`catch (RuntimeException)`이 삼키지 못하고 transaction 롤백, production의 `catch (Throwable)` 0건은 `git grep`으로 확인)
  - 재시작 모사: 스레드 종료 + 소유자 잠금 해제(finally) + lease와 backoff 컬럼 되감기(시간을 실제로 기다리지 않음). 앱 JVM 재기동은 실스택 런에서 실제 `kill -9`로 확인
- 모사하지 않는 것: PostgreSQL 자체 crash(WAL 복구), 부분 commit(PG는 원자), 다중 인스턴스 동시 실행, 장시간 provider 장애

## crash 지점 정적 표 (코드 독해, 측정 전)

- 열: 지점 ID, 경계, 앞에서 죽으면 / 뒤에서 죽으면 남는 durable 상태, 복구 주체, 기대 종료 상태
- 복구 주체 약어: `PRW` = `PaymentRecoveryWorker.poll`(job lease → provider 재호출, owner 적용), `LRW` = `LocationReservationService.recoverDue`, `CFW` = `CheckoutFinalizationService.finalizeDue`, `LSW` = `LocationRestockService.recoverDue`, `EXP` = `expireDueCheckouts`, `RETRY` = 구매자가 같은 Idempotency-Key로 요청 재시도

### 예약 단계

- 대상: `CartCheckoutServiceImpl`, `LocationReservationServiceImpl`, `ReservationWorkflowProcessor`

| ID | 경계 | 앞에서 죽으면 | 뒤에서 죽으면 | 복구 주체 | 기대 종료 상태 |
|---|---|---|---|---|---|
| R1 | `checkoutLocked` transaction(주문, workflow 의도, 로컬 재고 예약) commit | 흔적 0건 | 로컬: `RESERVED`. 원격: `RESERVATION_PENDING` + workflow `PENDING` | RETRY(같은 key replay), 로컬은 `EXP`, 원격은 `LRW`+`CFW` | 로컬: 구매자 미복귀 시 `EXPIRED` + 재고 복귀. 원격: `RESERVED` |
| R2 | `coordinator.admit`의 auto-commit(`releaseAdmissionHold`) | hold 유지(grace 뒤 due) | 즉시 due | `LRW` | 원격 `RESERVED` |
| R3 | `inventory.reserve` 호출 | location 효과 0건 | location에 `RESERVED`, 로컬 기록 `PENDING` | `LRW`(같은 idempotency key로 재호출, location이 같은 예약 반환) | `RESERVED`, 중복 예약 0건 |
| R4 | `persistLocationTransitions` transaction | R3 뒤와 동일 | location 기록 `RESERVED`, workflow `RESERVED`, checkout은 `RESERVATION_PENDING` | `CFW` | checkout `RESERVED` |
| R5 | `finalize` transaction(주문·checkout `RESERVED`, cart 비움) | R4 뒤와 동일 | `RESERVED` | 구매자 진행 또는 `EXP` | 진행 또는 `EXPIRED` |

### 결제 단계

- 대상: `CheckoutPaymentServiceImpl.submit`, `PaymentServiceImpl`

| ID | 경계 | 앞에서 죽으면 | 뒤에서 죽으면 | 복구 주체 | 기대 종료 상태 |
|---|---|---|---|---|---|
| P1 | `submit` 첫 transaction(PAYMENT_PENDING, attempt `NOT_STARTED`, recovery job `PROVIDER`) | R5 뒤와 동일 | 기존 창 1 | `PRW`(job `PROVIDER`) | provider 호출 재개, 승인 대기 |
| P2 | `reservePhase(AUTHORIZATION)` transaction(claim 41초, `AUTHORIZATION_PENDING`, 승인 deadline) | P1 뒤와 동일 | claim 점유, provider 호출 0건 | `PRW`(claim 만료 뒤 재호출) | 승인 대기 |
| P3 | `psp.perform(create-order)` | PayPal 주문 0건 | PayPal 주문 존재(`PAYER_ACTION_REQUIRED`), 저장 0건 | `PRW`(같은 `PayPal-Request-Id` → 같은 주문) | 승인 대기(주문 1개) |
| P4 | `finalizePhase(AUTHORIZATION)` transaction(provider order ID, approval URL) | P3 뒤와 동일 | 승인 대기 저장, job `PENDING` | `PRW`(`WAITING_FOR_BUYER`) | 구매자 승인, 미복귀 시 deadline 뒤 `VOIDED`로 닫고 재고 복귀 |
| P5 | `applyPaymentResult` transaction(PAYMENT_PENDING 반영) | P4 뒤와 동일 | PAYMENT_PENDING | `PRW`/구매자 | 위와 동일 |
| P6 | `completeApproval` 시작 transaction(claim, job 활성화) | 승인 대기 유지 | claim 점유 | `PRW`/`RETRY` | 승인·capture 또는 deadline 정리 |
| P7 | `psp.completeApproval`(authorize) | authorization 0건 | PayPal authorization 존재, 저장 0건 | `PRW`/`RETRY`(같은 request ID로 같은 authorization) | capture 진행 |
| P8 | `finalizePhase(AUTHORIZED)` transaction | P7 뒤와 동일 | `AUTHORIZED`, phase `CAPTURE` | `PRW` | capture |
| C1 | `inventory.claim`(원격, capture 전) | claim 0건 | location `CLAIMED`, 로컬 `RESERVED` | `PRW` → `claimBeforeCapture`(멱등 claim) | capture 진행 |
| C2 | `updateLocation(CLAIMED)` auto-commit | C1 뒤와 동일 | 로컬 위치 `CLAIMED`, workflow `RESERVED` | `PRW` | capture 진행 |
| C3 | `finish(workflow CLAIMED)` auto-commit | C2 뒤와 동일 | workflow `CLAIMED` | `PRW` | capture 진행 |
| P9 | `reservePhase(CAPTURE)` transaction(claim, `CAPTURE_PENDING`) | P8 뒤와 동일 | claim 점유, capture 요청 0건 | `PRW`(claim 만료 뒤) | capture |
| P10 | `psp.perform(capture)` | capture 0건 | **PayPal capture 존재, 저장 0건(돈 이동)** | `PRW`(같은 capture request ID → 같은 capture) | `PAID`, capture 1건 |
| P11 | `finalizePhase(CAPTURED)` transaction + job `APPLY` | P10 뒤와 동일 | 기존 창 2 | `PRW`(APPLY) | `PAID`, 정산 1건 |
| P12 | `applyPaymentResult` transaction(정산 journal, 재고 claim, `PAID`, fulfillment, `markOwnerApplied`) | P11 뒤와 동일 | `PAID` 완결, job `APPLY`가 아직 `PENDING` | `PRW`(재적용은 no-op) | `PAID`, 정산 1건 |
| P13 | `recovery.complete(job)` auto-commit | P12 뒤와 동일 | job `COMPLETED` | - | 종료 |

### 취소와 void 단계

- 대상: `CheckoutPaymentServiceImpl.cancel`, `finishRemoteCancellation`

| ID | 경계 | 앞에서 죽으면 | 뒤에서 죽으면 | 복구 주체 | 기대 종료 상태 |
|---|---|---|---|---|---|
| X1 | `cancel` transaction(`CANCEL_PENDING`, `prohibitNewCheckoutCapture`) | 취소 요청 소실 | `CANCEL_PENDING` | `CFW`(CANCEL_PENDING 큐), `PRW` | `CANCELLED` + 재고·예약 복귀 |
| X2 | `abandonUnstartedCheckout` transaction(attempt `VOIDED`) | X1 뒤와 동일 | attempt 종결(펜스) | `CFW` | `CANCELLED` |
| X3 | `reservePhase(VOID)`/`psp.perform(void)`/`finalizePhase(VOIDED)` | authorization 유지 | PayPal에서 void됨, 저장 0건 | `PRW`/`CFW` | authorization void 1건, `CANCELLED` |
| X4 | `coordinator.cancel` → location `cancel` 호출과 `updateLocation(RELEASED)`, `finish(CANCELLED)` | location 예약 유지 | location 해제됨, 로컬 기록 `RELEASE_PENDING` | `LRW`(compensate) | workflow `CANCELLED`, location 재고 복귀 |
| X5 | `finishRemoteCancellation` 마지막 transaction(`CANCELLED`) | X4 뒤와 동일 | `CANCELLED` | `CFW` | `CANCELLED` |

### 환불과 재입고 단계

- 대상: `OrderRefundServiceImpl`, `PaymentRefundWorkflow`, `LocationRestockServiceImpl`

| ID | 경계 | 앞에서 죽으면 | 뒤에서 죽으면 | 복구 주체 | 기대 종료 상태 |
|---|---|---|---|---|---|
| D1 | `reserveRefund` transaction(요청, 작업 행, 정산 예약, recovery job) | 환불 요청 소실 | 환불 작업 `PENDING`, job `PROVIDER` | `PRW`, `RETRY` | 환불 `COMPLETED` |
| D2 | `psp.refund` | PayPal 환불 0건 | **PayPal 환불 존재, 저장 0건(돈 이동)** | `PRW`(같은 provider request ID) | 환불 1건, 합계 불변 |
| D3 | `executeRefundOperation` `updateResult` transaction + job `APPLY` | D2 뒤와 동일 | 작업 `COMPLETED`, 주문 쪽 미적용(기존 창 3과 유사) | `PRW`(APPLY) | 정산 refund journal 1건 |
| D4 | `finalizeRefund` transaction(환불 `COMPLETED`, 정산 반영, 재입고 의도 또는 로컬 `restoreClaimed`, `markRefundApplied`) | D3 뒤와 동일 | 환불 완결, 원격 재입고 의도 `PENDING` | `LSW` | 재고 복귀, 재입고 1회 |
| D5 | `inventory.restock` 호출 | location 변화 0건 | location 재입고 반영, 의도 `PENDING` | `LSW`(같은 restock key, 멱등) | 재고 복귀 1회 |
| D6 | `restocks.finish(COMPLETED)` auto-commit | D5 뒤와 동일 | 의도 `COMPLETED` | - | 종료 |

## 시나리오

- 시나리오 5개가 위 표의 지점 전부를 포함, 지점마다 새 seller와 SKU로 독립 실행
  - A. 로컬 재고 checkout → 승인 → capture → `PAID` (R1, R5, P1–P12)
  - B. 원격 location 1개 checkout → 승인 → claim → capture → `PAID` (R1–R5, P1–P13, C1–C3)
  - C. 원격 checkout 후 승인 대기에서 구매자 취소(void) (X1–X5)
  - D. B 이후 환불과 원격 재입고 (D1–D6)
  - E. A 이후 로컬 환불 (D1–D4, 로컬 재입고)
- 복구 방식 2개를 모든 지점에 적용
  - V1: worker만(구매자 복귀 0건). 승인 deadline과 checkout 만료 시각까지 되감은 뒤 실제 worker를 동기 호출
  - V2: 구매자가 중단된 요청을 같은 key로 재시도한 뒤 worker 호출

## 가설과 예측

### H1: 전수 수렴

- 주장: durable intent, 안정 request ID, lease 만료, 멱등 location 계약 덕분에 정적 표의 모든 지점이 종료 상태로 수렴하고 불변식을 지킴
- 예측(측정 전 고정)
  - H1a: 시나리오 A, B(결제 전진 경로)의 모든 지점(V1, V2)에서 수렴 라운드 `≤ 6`, 불변식 위반 0건
  - H1b: 시나리오 C, D, E(취소, 환불, 재입고 경로)에서 비수렴 또는 불변식 위반 지점 `≥ 1`개, 신뢰도 약 35%
    - 근거 1: 이 경로의 기존 crash 증거가 가장 얕은 상태(환불 응답 유실 1건)
    - 근거 2: 취소 경로의 `finishRemoteCancellation`이 transaction 밖 location 호출과 상태 전이를 혼합
  - H1c: 결함이 발견되면 그 지점은 외부 호출 뒤(provider가 이미 처리) 또는 auto-commit 연속 구간(R2, C2, C3) 중 하나. 이 두 계열이 아닌 곳에서 발견되면 예측 기각
- 판정 규칙(측정 전 고정)
  - 지지: 열거 지점 전체에서 비수렴 0건
  - 부분 지지: 비수렴이 있으나 근본 원인이 하나(그 지점을 결함으로 기록하고 좁은 층에서 수정)
  - 기각: 서로 다른 근본 원인 `≥ 3`개

### H2: 경계 수

- 주장: 경계 수는 기존 증거(3 case)가 암시하는 범위의 수십 배
- 예측: 시나리오별 외부 호출 경계는 A 3(±1), B 5(±1), C 2~4, D 2(±1), E 1; DB 쓰기 경계(commit과 auto-commit 단건)는 A 40~120, B 70~200, C 40~120, D 20~70, E 15~50. 합 `N`은 190~560
- 기존 3 case가 덮는 경계 비율: 합 `N`의 `≤ 2%`(3 case × 앞/뒤 중 1개 경계씩)

### H3: 대안 비교(비용 대비 검출력)

- 비교 대상: (a) 기존 3개 창만, (b) 무작위 chaos(같은 실행 수 k), (c) 전수 열거
- 방법: 씨딩 결함 3개를 임시로 심고(커밋 0건) 각 전략의 검출 여부를 비교
  - 결함 M1: capture 결과 저장 뒤 `markAttemptForApplication` 제거(재시작 뒤 owner 적용 소실)
  - 결함 M2: 원격 `claim` 응답 처리에서 위치 `CLAIMED` 기록 순서 변경(기록 전 workflow 종결)
  - 결함 M3: 환불 재시도에서 provider request ID를 매번 새로 발급(이중 환불 가능)
- 예측
  - (c) 전수: M1~M3 전부 검출
  - (a) 기존 3창: M1만 검출(창 2와 일치)
  - (b) 무작위 `k = 3`: 검출 확률 `≤ 20%`
  - 필요한 `k` 산식: (c)의 실패 지점 수 `f`와 전체 `N`에서 `1 − C(N−f, k)/C(N, k)`
- 비용 지표: 실행당 평균 시간, 총 시간, 검출 결함 수, 결함당 비용

### H4: 2회 연속 crash

- 주장: 복구 도중 두 번째 crash가 나도 수렴(복구 자체도 crash-safe)
- 예측: 시드 고정 무작위 부분집합(시나리오당 `≥ 60`쌍)에서 비수렴 0건. 단 H1에서 발견된 결함 지점이 포함된 쌍은 제외하고 별도 보고
- 시드: 결과 표에 기록, 쌍 선택은 시드만으로 재현

### H5: 복구 재실행 no-op

- 주장: 수렴 후 복구 worker 재실행의 DB 상태, provider 호출, location 이력 변화 0건
- 예측: 모든 수렴 지점에서 no-op. 위반이 있으면 그 지점은 결함으로 기록

## 불변식 (모든 지점의 수렴 뒤 단정)

| ID | 불변식 | 확인 방법 |
|---|---|---|
| I1 | 종료 상태: checkout, 주문, attempt, 환불 작업, workflow, 재입고 의도가 비종료 상태 0건 | DB 질의 |
| I2 | 재고 보존: `available + reserved + claimed`(로컬), location 모델 `available + RESERVED + CLAIMED` = 초기값. 환불 완결 시 재입고 반영 | `InventoryService.find`, location 모델 |
| I3 | capture 중복 0건: authorization당 capture ID 1개, 정산 capture journal `≤ 1` | PayPal stub 호출 기록, `settlement_journal` |
| I4 | void와 capture 배타: 같은 authorization에 void와 capture가 모두 호출된 경우 0건. 어느 쪽도 아닌 authorization 0건 | stub 호출 기록 |
| I5 | 환불 중복 0건: stub 환불 누계 = 완료 환불 합, 환불 ID 중복 0건 | stub 누계, 환불 작업 행 |
| I6 | 정산 순액: `capture journal − refund journal`이 `PAID`이면 capture 금액 − 완료 환불, 비결제이면 0 | `settlement_journal` |
| I7 | 풀리지 않은 lease 0건: 수렴 뒤 `lease_until > now()`인 행 0건 | DB 질의 |
| I8 | 복구 재실행 no-op(H5) | 상태 지문과 호출 수 비교 |
| I9 | 주문-결제 일치: `PAID` ⇔ PayPal capture 존재(환불 보상 제외), `PAID` 아니면 capture 0건 또는 전액 환불 | stub, DB |

## 방법

- 열거 알고리즘
  1. 골든 실행: 시나리오를 crash 없이 재생하며 경계를 순서대로 기록(DB commit, auto-commit 쓰기, 외부 호출). 경계마다 호출 stack에서 production 메서드 이름과 대상 table을 뽑아 라벨 생성
  2. 경계 `i`(1..N)마다 새 fixture로 시나리오 재생 중 `i`번째 경계의 앞/뒤에서 crash 신호 발생
  3. 복구: lease, backoff, 승인 deadline, checkout 만료 컬럼 되감기 후 worker 최대 12라운드 동기 호출, 모든 큐가 비면 종료
  4. 불변식 I1~I9 단정, 수렴 라운드 수 기록
- 되감는 컬럼(되감지 않는 것: 금액, 상태, 요청 ID)
  - `payment_recovery_job.lease_until`, `available_at`, `payment_attempt.provider_call_claim_until`, 승인 deadline(V1만)
  - `order_inventory_reservation_workflow.lease_until`, `next_attempt_at`, `order_inventory_restock.next_attempt_at`, `buyer_checkout.finalizer_lease_until`, `purchase_order.checkout_expires_at`(V1만)
- 2회 crash 순서: 지점 `i` crash, 복구 중 `j`번째 경계 crash, 최종 복구
  - `(i, j)` 선택: 시드 `S`
- 환경: Testcontainers `postgres:18.6`, PayPal은 `MockWebServer`(프로토콜 수준, 같은 `PayPal-Request-Id` 멱등 재현), location은 `MockWebServer` 위 상태 모델(예약 멱등, 취소 tombstone, restock key 멱등)
- 실스택(헤드라인 2건): 실제 PayPal Sandbox + 실제 location runtime 2개 + 앱 JVM을 `kill -9`로 종료 후 재기동
  - 시나리오 1: capture 요청 전송 뒤 응답 저장 전 (P10 뒤)
  - 시나리오 2: claim과 환불 restock 사이 (D4와 D5 사이)
  - 기존 하네스 `load-tests/split-location-e2e`, `load-tests/paypal-real-fault` 방식 재사용(매개변수만 추가)
- 호스트: `measure-lock.sh` 보유 구간에서 Gradle과 Docker 실행
  - 시작 조건: VM load1 `< 4`, 호스트 load1 `< 12`
  - 결과에 기록: 시작과 끝 load1, aiops 컨테이너 수

## 관측 계획과 GUI 증거

- 단위 테스트 수준 열거는 time-series 산출물이 없음 → GUI N/A(사유: 지점당 수백 ms의 결정적 재생이며 관측할 시계열 0건)
- 실스택 `kill -9` 런은 실제 Grafana 패널로 수렴 곡선 캡처(1600×720, 짧은 시간 창)
  - 패널(단일 지표): `atlas_payment_recovery_jobs{status}`(복구 backlog), `atlas_payment_recovery_stage_oldest_due_age_seconds`(가장 오래된 due), `atlas_order_inventory_recovery_oldest_pending_age_seconds`(예약·claim 복구 대기), reservation outbox 대기 수
  - kill 시각과 재기동 시각, 수렴 시각을 패널의 annotation 또는 시간 창 경계로 표시
- 이미지는 `evidence` 브랜치 `pr-<N>/`에 게시, raw URL, sha256, 시간 창을 문서에 기록

## 범위 밖 결정

| 항목 | 이유 | 재검토 조건 |
|---|---|---|
| PayPal 웹훅 재시도, 정산 지급 dispatch | 결제 saga 본선이 아님. 별도 outbox와 lease 경로 | 웹훅 경로에서 돈 이동 결함이 보고될 때 |
| PostgreSQL 프로세스 crash(WAL 복구) | commit 원자성은 PG 책임. 이 실험은 애플리케이션 경계 | 동기 복제 failover 실험([EXP-066](EXP-066-db-outage-convergence.md) 후속) |
| 다중 인스턴스 동시 crash | 소유자 잠금이 JVM 안 한정([EXP-118](EXP-118-multi-instance-assumption-audit.md)) | 인스턴스 2개 이상 상시 운영 결정 |
| H3 대안 비교(씨딩 결함 M1~M3) | 작업 한도 안에서 미실행 | 이 열거가 실제 결함 1건을 찾았으므로 비교는 씨딩 결함 3개를 심고 같은 명령 재실행(M1 capture request ID 매번 새로 발급, M2 restock key 재시도마다 변경, M3 claim 기록 순서 반전) |
| 실스택 `kill -9` 3시나리오 | 하네스 구동 미검증 | `REAL_SANDBOX_OPT_IN=YES CRASH_FLOW=1 EVIDENCE=1 load-tests/split-location-e2e/run-local.sh` 1회 실행과 Grafana 캡처 |
| 시간 의존 동작(approval TTL, 29일 authorization 만료) | 컬럼 되감기로 치환. 실제 시간 경과 0건 | 실 Sandbox에서 deadline 경과 재현이 필요할 때 |

## 결과

- 사전 등록 커밋 `a7a0e1ec`(2026-12-10) 이후 측정. 예측 수정 0건, 불일치는 `예측과 다름`으로 기록
- 환경: macOS arm64, JDK 25, Testcontainers `postgres:18.6`, 측정 잠금 보유 구간(시작 load1 호스트 2.75, VM 1.15, aiops 컨테이너 0), 호스트 load1 3.97~4.75
- 실행 명령: `ATLAS_CRASH_SEED=20261210 ./gradlew :atlas-application:test --tests 'com.atlas.crash.SagaCrash*IntegrationTest'`(약 3분 45초)

### 경계 수 (골든 실행에서 기계적으로 계수)

| 시나리오 | 외부 호출 | DB 경계 | 합 |
|---|---:|---:|---:|
| PAY_LOCAL | 3 | 12 | 15 |
| PAY_REMOTE | 5 | 19 | 24 |
| PAY_SPLIT(location 2) | 7 | 20 | 27 |
| PAY_CLAIM_REJECTED | 6 | 24 | 30 |
| CANCEL_LOCAL | 3 | 14 | 17 |
| CANCEL_REMOTE | 3 | 14 | 17 |
| CANCEL_AFTER_APPROVAL_LOCAL | 4 | 16 | 20 |
| CANCEL_AFTER_APPROVAL_REMOTE | 5 | 21 | 26 |
| REFUND_LOCAL | 1 | 4 | 5 |
| REFUND_REMOTE | 2 | 6 | 8 |
| REFUND_SPLIT | 2 | 6 | 8 |
| 합 | 41 | 156 | 197 |

### 실행 수와 판정

| 항목 | 값 |
|---|---:|
| 단일 crash 실행(경계 197 × 앞/뒤 × 복구 방식 2) | 788 |
| 2회 crash 실행(시나리오당 6쌍 × 2, 시드 20261210 + 시나리오 순번) | 132 |
| 불변식 위반(수정 전, 간헐) | 2회 관측(둘 다 I8): 최초 실행 `REFUND_SPLIT` V1 3번 경계 뒤, CI 48441979515 `CANCEL_REMOTE` V1 1번 경계 뒤 |
| 수정 뒤 두 클래스 전체 재실행(시험 48개: `SagaCrashLocal…` 18 + `SagaCrashRemote…` 30) | 3회, 실패 0건 |
| 지점당 평균 시간 | 약 208ms |

### I8 간헐 위반의 원인과 수정(CI 48441979515)

- 관측: PR #1244 CI 4/4 샤드, `CANCEL_REMOTE` V1 `1/AFTER`(첫 DB commit 뒤)에서 I8 위반 1건
  - 메시지: `provider call on replay: GET /v1/reporting/transactions x1`
- 원인: 복구 코드가 아니라 같은 컨텍스트에 뜬 `PayPalReconciliationWorker`의 예약 호출
  - `@Scheduled(initialDelay = 60_000)`(거래 대조)와 `initialDelay = 90_000`(분쟁 대조와 환불 대조)
  - 컨텍스트 기동 60초와 90초 뒤 PayPal stub을 한 번씩 호출(`fixedDelay` 24시간, 클래스당 각 1회)
  - I8은 수렴 뒤 복구 재실행 구간의 provider 호출 수 전체를 비교
  - 그 구간에 이 호출이 떨어지면 복구와 무관하게 실패
  - 호출 시각이 기동 시각으로 고정이라 어느 경계가 맞을지는 시험 진행 속도가 결정 → 간헐
- 시간 일치 증거(CI 로그, 같은 클래스)
  - 컨텍스트 `Started` 00:43:16.743
  - 거래 대조 경고 00:44:16.754(+60.011초), 분쟁 대조 경고 00:44:46.744(+89.999초)
  - 실패한 `CANCEL_REMOTE` 시험 구간 00:44:16~00:44:26(9.964초)
- 원인 재현: 수정 전 트리에서 두 worker 메서드를 직접 호출
  - stub 호출 집계 증가: `GET /v1/reporting/transactions` 1, `GET /v1/customer/disputes` 1, `POST /v1/oauth2/token` 1
  - 회귀 시험 `noBackgroundReconciliationCanTouchTheProviderCallCounts`: 수정 전 실패, 수정 뒤 통과
- 수정(운영 기본값 불변): `atlas.payment.paypal.reconciliation.worker.enabled`(기본 켜짐) 추가, crash 열거 컨텍스트에서 `false`
  - `PayPalReconciliationWorkerEnabledTest` 3건: 기본 켜짐, `false`이면 꺼짐, provider가 PayPal이 아니면 꺼짐
  - 대안 기각: I8 비교에서 두 경로만 제외
  - 기각 이유: 환불 대조(`reconcileRefunds`)는 `getRefundSnapshot` 뒤 `applyRefund`로 DB 상태까지 바꿀 수 있어 호출 수만 가리면 부족
- 최초 실행의 `REFUND_SPLIT` 1건: ✓ 결정(가정) 같은 원인
  - 그 실행의 감사 메시지는 호출 경로를 남기지 않아 직접 확인 불가
  - 이전 개정의 재현 시도: 3번 경계 고정 재실행 7회(결과 `OK` 7/7), 클래스 전체 3회와 CI 2회 위반 0건
  - 호출 시각이 기동 60초·90초로 고정, 재현 0회와 모순 0건
  - 재검토 조건: 수정 뒤 `provider call on replay` 위반이 1건이라도 나오면 이 가정 폐기

### 발견한 결함: 승인 deadline 뒤 worker의 capture 선행

- 지점: `PAY_CLAIM_REJECTED`(원격 claim이 만료로 거절되는 구성)에서 14번(승인 시작 commit)~16번(승인 결과 저장) 경계 앞뒤 5개 지점이 V1(worker만)에서 `paid=false but captured=true`
- 원인: `PaymentServiceImpl.resolveExpiredApproval`이 checkout에서 `reconcileCheckout`을 불러, 구매자 승인 뒤 authorize와 capture가 같은 호출 안에서 연속 실행
  - 원격 재고 checkout의 capture 선행 조건: claim 확인([ADR-0064](../02-decisions/adr/ADR-0064-order-inventory-just-in-time-lease-claims.md))
  - claim이 거절되면 capture 후 환불로 끝남
- crash와 무관: 구매자가 승인만 하고 돌아오지 않으면 crash 0건에서도 재현
  - 회귀 테스트 `abandonedApprovalIsNotCapturedBeforeTheRemoteClaimIsConfirmed`: 고치기 전 PayPal capture 요청 1건(기대 0), 고친 뒤 0건
- 수정: checkout 경로를 승인 확인까지만 하는 `reconcileCheckoutAuthorization`으로 교체(3줄)
  - claim 후 capture: 기존 owner 적용 경로가 담당
- 수정 뒤 전체 재실행에서 같은 지점 5개 모두 통과

### 가설 판정

| 가설 | 판정 | 비고 |
|---|---|---|
| H1a PAY 경로 전 지점 수렴 | 부분 지지 | `PAY_LOCAL`, `PAY_REMOTE`, `PAY_SPLIT` 전 지점 통과. 결함은 claim 거절 구성에서 발견 |
| H1b 취소, 환불, 재입고에서 비수렴 `≥ 1` | 기각(예측과 다름) | 취소 4개, 환불 3개 시나리오에서 결함 0건. I8 간헐 2건은 복구 결함이 아니라 시험 컨텍스트의 PayPal 대조 worker 호출(위 절) |
| H1c 결함은 외부 호출 뒤 또는 auto-commit 연속 구간 | 기각(예측과 다름) | 결함은 crash 지점이 아니라 정상 경로의 순서 오류. crash 열거는 단지 V1 복구가 그 경로를 타도록 설정 |
| H2 외부 호출 경계 수 | 지지 | 예측 범위 안(A 3, B 5, D 2, E 1) |
| H2 DB 경계 수 | 기각(예측과 다름) | 실측 4~24, 예측 15~200. 예측이 3~10배 큼 |
| H2 기존 3 case 비율 `≤ 2%` | 지지 | 3/197 = 1.5% |
| H3 대안 비교(씨딩 결함) | 미실행 | 범위 밖 결정 표 참조 |
| H4 2회 crash | 지지 | 132건 비수렴 0건 |
| H5 복구 재실행 no-op | 지지 | 최초 실행 786/787 지점 no-op, 예외 1건과 CI 1건은 시험 컨텍스트의 PayPal 대조 worker 호출로 확정. worker를 끈 뒤 전체 재실행 3회 위반 0건 |

### 실스택 kill -9

- 환경: 실제 PayPal Sandbox, 실제 location runtime 2개(각자 PostgreSQL), 호스트 ATLAS JVM, Toxiproxy + TLS passthrough relay로 응답을 붙잡은 채 `SIGKILL` 후 재기동
- 실행: `REAL_SANDBOX_OPT_IN=YES CRASH_FLOW=1 EVIDENCE=1 load-tests/split-location-e2e/run-local.sh` (락 획득 시 load1 호스트 6.16·VM 1.15, aiops 컨테이너 0)
- 재기동 뒤 복구는 앱 자신의 worker가 수행(별도 개입 0건). 시간 값은 맥락용

| 시나리오 | kill 지점(실제 durable 상태) | 검증 | kill→healthy s | healthy→수렴 s | kill→수렴 s |
|---|---|---|---:|---:|---:|
| K1 | capture 요청 전송 후 응답 미수신(앱 `UNKNOWN`, capture id 0, PayPal capture 0건) | 부분(13/15) | 5.4 | 6.3 | 11.7 |
| K2a | 환불 완료, location A가 restock 적용, 응답 유실 | 성공(10/10) | 5.4 | 85.1 | 90.5 |
| K2b | 환불 완료, restock 의도 PENDING, location A에 요청 미도달 | 성공(10/10) | 5.4 | 85.1 | 90.5 |

- 검증 77건 중 75건 통과
  - 실패 1: kill 직전 PayPal capture 수(기대 1, 실제 0)
  - 실패 2: kill 직전 attempt 상태와 capture id(기대 CAPTURE_PENDING이고 없음, 실제 UNKNOWN이고 없음)

#### 실행하지 못한 부분

- 목표했던 "PayPal에 capture가 생긴 뒤 응답 저장 전 kill"(K1 AFTER)은 실스택에서 재현 실패(2회)
  - 두 번 모두 capture 요청이 PayPal 도달 전 앱 상태 `UNKNOWN`, kill 시점 PayPal capture 0건
  - TLS handshake를 통과시키고 응답만 붙잡는 relay로 바꿔 재시도했으나 같은 결과(relay 도달 실패로 추정, 원인 미확정)
  - 대신 이 실행은 "capture 요청이 상대에 닿지 못한 채 kill"을 검증했고, 재기동 뒤 복구가 capture 1건·정산 1건으로 수렴
  - `capture가 이미 존재하는` 경우의 검증 범위: 테스트 수준(P10 AFTER, MockWebServer) 한정

#### GUI 증거

- 도구: Grafana + Prometheus(공식 image renderer, 1600×720). 앱 JVM이 죽어도 끊기지 않도록 postgres-exporter가 DB에서 직접 센 값을 쓴 이유는 `kill -9` 동안 앱 gauge에 공백이 생기기 때문
- 실행: 실제 PayPal Sandbox, location runtime 2개, `OBS_EXTRA=1 CRASH_FLOW=1 EVIDENCE=1 run-local.sh` 1회(검증 77건 중 75건 통과, 실패 2건은 K1 kill 직전 상태로 위 "실행하지 못한 부분")
- 락 획득 시 load1 호스트 3.82, VM 1.6, aiops 컨테이너 0
- 시간 값은 맥락용, 아래 두 장이 보이는 것은 "kill 직전 PENDING, 재기동 뒤 COMPLETED" 한 가지

![k2a-restock-intents](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1244/k2a-restock-intents.png)

- K2a(location A가 restock 적용 뒤 응답 유실): sha256 `b8025f4afc9bc0247523def749335ba70a6b9ce2be8984df7051677fc310f096`
- 시간 창: 2026-12-10 11:13:30~11:15:30 KST, kill 11:13:50, 재기동 11:13:58, 수렴 11:15:21
- 보는 법: 파란 `PENDING`이 kill 직후 1로 올라 `kill -9` 구간(붉은 영역)을 지나 11:15:21에 0으로 내려가고 초록 `COMPLETED`가 1로 증가. 재기동 뒤 앱 lease(90초)가 풀린 다음 복구 worker가 같은 restock key로 수렴

![k2b-restock-intents](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1244/k2b-restock-intents.png)

- K2b(location A에 요청 미도달): sha256 `be4e73990e9510939d9c50e7c9cb7732811b8459caceaf1b391343d6713fba25`
- 시간 창: 2026-12-10 11:15:46~11:17:46 KST, kill 11:16:06, 재기동 11:16:14, 수렴 11:17:37
- 보는 법: `COMPLETED` 1(앞선 K2a 몫)이 유지되다가 `PENDING` 1이 11:16:08에 생기고 11:17:40에 `COMPLETED` 2로 바뀜. 값은 스택 전체 합계라 K2a 몫 포함

#### 게시하지 않은 캡처

- 이번 실행이 만든 6장은 아래 이유로 미게시(파일은 로컬 결과 폴더에만 존재)
  - `k2a-jobs`, `k2b-jobs`(복구 job 수): job이 kill 전에 끝나 선이 평평, 복구 진행 표시 0건
  - `k2a-logs`, `k2b-logs`(Loki 로그 뷰): 실제 로그지만 `PayPalReconciliationWorker`의 Sandbox 거래 불일치 WARN이 화면을 채워 복구 흐름 표시 0건. LogQL에서 그 클래스를 제외하도록 질의 변경(변경 뒤 재실행 0회)
  - `k1-jobs`, `k1-leases`: K1이 의도한 상태(PayPal capture 1건, 앱 `CAPTURE_PENDING`) 도달 0회, 위 "실행하지 못한 부분" 참조
- Jaeger trace: ✗ 0건
  - 앱 span 조회 실패 메시지: `Unexpected non-whitespace character after JSON at position 4`
  - 재검토 조건: `/api/traces` 응답 본문을 확인해 JSON 경로를 바로잡은 뒤 1회 실행

#### 철회 목록

- 원래 게시한 7장은 전부 **No data** 화면이라 증거 사용 0건. 파일은 evidence 브랜치에 잔존, 문서·PR 본문 링크 0건
  - 이전 개정이 "데이터가 있던 1장"이라 한 `k1-jobs-recovery-jobs.png`도 열어 보니 No data(철회 시점 sha256 대조 완료)
- 원인: 패널이 `atlas_crash_recovery_jobs` 같은 질의 이름만 조회
  - postgres-exporter 사용자 질의의 지표 이름은 `<질의 이름>_<컬럼 이름>`(예: `atlas_crash_recovery_jobs_jobs`)이라 시리즈 0건
  - 이번 실행의 사전 확인에서 4개 지표가 시리즈 4, 4, 3, 5건으로 확인
  - 이전 개정의 "첫 질의만 시리즈 생성" 설명은 근거 없는 추정으로 정정

| 철회 이미지(경로, 링크 아님) | 당시 패널 질의 | 원 게시 시간 창(KST) | 사유 | sha256(철회 시점) |
|---|---|---|---|---|
| `https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1237/k1-jobs-recovery-jobs.png` | `atlas_crash_recovery_jobs` | 06:07:20~06:07:52 | No data(이전 개정이 데이터 있음으로 오기) | `b9d2ee4e56ee1826b84edb92b59d98ce171df9564f06583ed0785f17afabaf66` |
| `https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1237/k1-checkouts-checkouts-open.png` | `atlas_crash_checkouts_open` | 06:07:20~06:07:52 | No data | `b5493a203076597c38ea4ac013fb98d1c41780c1b178a1ced82c0671dcfb5b0b` |
| `https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1237/k1-leases-leases-held.png` | `atlas_crash_leases_held` | 06:07:20~06:07:52 | No data | `141f73fad4694612277aaebb369cdda120361734493c9613c2021dba8d5f5811` |
| `https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1237/k2a-leases-leases-held.png` | `atlas_crash_leases_held` | 06:08:19~06:10:09 | No data | `141f73fad4694612277aaebb369cdda120361734493c9613c2021dba8d5f5811` |
| `https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1237/k2a-restock-restock-intents.png` | `atlas_crash_restock_intents` | 06:08:19~06:10:09 | No data | `971a0fab84d91b0253bdbf5c57e31569f22e552681a56e600e51bc36cea01fcd` |
| `https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1237/k2b-leases-leases-held.png` | `atlas_crash_leases_held` | 06:10:28~06:12:19 | No data | `141f73fad4694612277aaebb369cdda120361734493c9613c2021dba8d5f5811` |
| `https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1237/k2b-restock-restock-intents.png` | `atlas_crash_restock_intents` | 06:10:28~06:12:19 | No data | `971a0fab84d91b0253bdbf5c57e31569f22e552681a56e600e51bc36cea01fcd` |

#### 하네스 정정(이번 실행에서 확인)

- K2a의 첫 실행은 정상 결제 capture 응답이 `PAYMENT_UNKNOWN`으로 끝남: capture relay가 연결 단위가 아니라 전역 바이트 수로 붙잡은 탓에 `hold()` 전 정상 응답까지 붙잡힘. 연결별 무장으로 수정, 재실행에서 S2 통과
- 결제 제출이 승인 URL 없이 200(`PAYMENT_UNKNOWN`): Colima VM의 DNS 조회가 4.00초(`time_namelookup`)라 Toxiproxy가 upstream 호스트명을 풀면 앱 connect timeout 2초를 넘김. 호스트에서 IP를 풀어 upstream에 지정해 해소(호스트 직접 조회 0.003초)

### 한계

- 단일 JVM, 단일 인스턴스, PayPal과 location은 프로토콜 수준 MockWebServer(location 모델은 실제 서비스 규칙의 코드 독해 수준 재현)
- 시간은 lease와 backoff 컬럼 되감기로 치환, 실제 대기 0건
- `Error` 기반 crash의 한계: JVM 즉사가 아니라 스택 해제 동반
  - `finally`의 DB 쓰기가 즉사보다 관대하게 반영될 가능성
  - 완화: 경계 훅이 죽은 프로세스의 이후 경계를 전부 차단
- 경계 라벨 기준: 호출 stack의 production 메서드 이름(같은 commit 안의 질의 순서 구분 0건)

## 참고 자료

- 열어 본 출처만 기재(작성 시점에 외부 문서 0건 열람, 결과 절에서 추가)
- 저장소 내부: `PaymentWorkflowCrashWindowIntegrationTest`, `ReservationWorkflowProcessor`, `PaymentRecoveryRepository`(abandoned claim 계수), `PaymentServiceImpl.finalizePhase` Javadoc(인프라 전제 ADR-0106 C4)
