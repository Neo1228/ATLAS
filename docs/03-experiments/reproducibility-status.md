# 대표 실험 재현성 현황

- 상태: ✓ 감사, 문서화 완료(2026-12-01, 2026-12-06 등급 갱신)
  - 2026-12-01 감사에서도 Docker, Gradle, k6 실행과 수치 재측정은 `설계상 제외`(정적 판정 범위, 실행은 각 실험 재현 경로)
  - 등급은 이 문서 갱신 시점(2026-12-01, EXP-153·154는 2026-12-06)의 저장소, 검증 기록 기준
- 목적: 각 대표 수치의 재현 등급 구분 — **clone 후 문서 명령으로** 재측정 가능 / 판정, 정확성만 재현 가능 / 재현 불가. 면접, 리뷰에서 "이 숫자 어떻게 다시 확인하나"에 바로 답할 문서
- 방법: 정적 판정
  - `git ls-files` / `git rev-list --all --objects` / `git cat-file` / 상대 링크 검사 / 스크립트 / 원자료 존재 확인
  - Docker, Gradle, k6 실행: `설계상 제외`(정적 판정 방법, 근거는 `git ls-files`·`git cat-file` 확인)
- 원자료 커밋 정책: [실험 체크리스트](experiment-checklist.md) 기준에 따라 원본 덤프 미커밋. 이 문서는 "무엇이 커밋되어 있는가"만 기록

## 등급

| 등급 | 뜻 |
|---|---|
| A | clone + 문서 명령으로 핵심 수치 재현 |
| B | clone + 문서 명령으로 **정확성, 판정** 재현, 성능 수치는 하네스 부재로 재측정만 가능 |
| B+ | B 중 재측정 경로 문서화. 원자료 부재로 수치 재계산 불가 |
| C | 스크립트, 원자료의 저장소 부재로 수치 재현 불가 |
| D | 문서 명령 자체의 실패 |

B+는 구동 스크립트와 SQL의 저장소 이관까지 마친 등급. 원자료와 fixture 부재로 수치 재계산은 불가

## 대표 실험 11개

### 원장 증분 집계(9.7M행, 937.6→1.3 ms)

등급: B(정확성) / B(9.7M 재구성, 방향) / A−(392k 방향)

실험: [EXP-115](EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md), [EXP-114](EXP-114-seller-statement-projection-and-transition-signals.md), [EXP-144](EXP-144-exp-115-ledger-driver-rewrite-and-392k-direction.md)

근거: 마감 경계, 첫 쓰기 xid 틈은 `SellerLedgerBoundedReadIntegrationTest`, 마감 불일치 탐지는 `SettlementLedgerAuditIntegrationTest`의 `BALANCE_CHECKPOINT_DRIFT`가 검증

2026-12-01에 판매자 락 안 환불 분개 구동기를 [`load-tests/settlement/ledger-driver/`](../../load-tests/settlement/ledger-driver/README.md)로 다시 써서 392k 판매자에서 before/after 방향 재현(EXP-144)

같은 구동기의 `SCALE=9.7m`으로 항목 9,699,928행 재생성, 1m 판매자에서 버퍼
138,571(원 138,633)과 방향 재현

p50은 263~614 ms로 원 937.6 ms와 상이

9.7M 원 측정 구동기(`run_cell.sh`, `check_e.sql`, `cleanup.sql`, `restore_e.sql`)는 여전히 이력에 부재

### MVCC 체크포인트 경계

등급: B

실험: EXP-115

근거: `SellerLedgerBoundedReadIntegrationTest`의 `foldNeverPassesAnUncommittedEntryOfAWriterUnderAnotherRole`와 `anEntryThatIsItsTransactionsFirstWriteHasItsXidBeforeItsIdClock`가 경계와 첫 쓰기 xid 틈을 검증

### 검색 tiering, 조기 종료

등급: B+

실험: [EXP-126](EXP-126-product-search-common-gram-top-tier.md)

근거: 비교 변형 SQL(A0, A1, A1F,
A2, B1000), 측정 함수(`bench.sql`), 현재 S를 [`load-tests/catalog-search/variants/`](../../load-tests/catalog-search/variants/README.md)로 이관

`S.sql`은 `extract-S.py`로 현재 `ProductRepository.searchPublic`에서 추출

질의 fixture 생성(`fixture-load.sql`), `bench_variant` 등록 스크립트, 320표본 원자료 부재로 문서 수치 재계산 불가

### 결제 멱등, 캡처 claim

등급: B−

실험: [EXP-129](EXP-129-payment-provider-phase-claim-multi-instance.md), [EXP-119](EXP-119-paypal-request-id-retention.md)

근거: claim 시험 커밋

문서의 provider 호출 수 원자료 부재

### 다중 인스턴스 2-JVM 계수

등급: B

실험: [EXP-118](EXP-118-multi-instance-assumption-audit.md)

근거: 인증 버스트, 크래시, 비용, 결제
경합, RR 프록시, JWT, PayPal stub 8개를 [`load-tests/multi-instance/auth/`](../../load-tests/multi-instance/auth/README.md)로 이관(원본
이관, 2026-12-01 감사 실행은 `설계상 제외`: 정적 감사 범위)

실행에는 미이관 `app.sh`, `paypal.env`, `cpu.py` 필요, 113/112 같은 2-JVM 호출 수 원자료는 저장소에 부재

스크립트 재측정만 허용

### 로그인 풀 붕괴

등급: B−

실험: [EXP-051](EXP-051-login-herd-connection-nesting.md)

근거: 시나리오를 [`load-tests/login-herd.js`](../../load-tests/login-herd.js)로 재작성(2026-12-01 감사 실행은 `설계상 제외`: 정적 감사 범위)

문서의 성공 수, p50/p95 검증용 원자료 부재

중첩 연결 원인은 `LoginConnectionPoolIntegrationTest` 2건이 검증

### Kafka 첫 전달 순서

등급: B

실험: [EXP-091](EXP-091-kafka-first-delivery-order.md), [EXP-100](EXP-100-kafka-first-delivery-fix-real-stack.md)

근거: 재현기, 실 스택 스크립트 커밋

이슈 #836에서 원래 부하 조건의 `none` 모드 재시도가 108 시행-phase 위반 0(95% 상한 2.8%) 기록, 재현기 단순화로 원 관측 미재현 원인은 문서가
구분

`real` 모드 구동 스크립트, 260,925 분모 생성 분석 스크립트는 이력에 부재로 재계산 불가

### 동기 복제 손실, 정족수

등급: B

실험: [EXP-117](EXP-117-distributed-upgrade-candidates-reproduction.md)

근거: C4 하네스를 [`load-tests/replication/`](../../load-tests/replication/README.md)으로 이관

결정 가드 시험 커밋

### 분산 재고(분할 출고)

등급: A−

실험: [EXP-054](EXP-054-location-split-allocation.md), [EXP-127](EXP-127-multi-account-low-stock-hoarding-mitigations.md)

근거: 분할 출고 시험 커밋

문서의 gradle 명령 패키지명 오류는 이 문서 작업에서 수정

### 예약 webhook 전달 지연과 2-instance batch

등급: B(2-load, 4gen, 3-load, batch poller 커밋)

실험: [EXP-153](EXP-153-webhook-delivery-and-batch-2-instance.md)

근거: 하네스 [`load-tests/run-hot-sku-coordinator.sh`](../../load-tests/run-hot-sku-coordinator.sh), [`load-tests/compose-hot-sku-coordinator.yaml`](../../load-tests/compose-hot-sku-coordinator.yaml), 집계 [`load-tests/hot-sku-coordinator-report.py`](../../load-tests/hot-sku-coordinator-report.py)

```sh
CALLBACK_URL=http://webhook-sink/notify \
APP_REPLICAS=2 APP_CPUS=4 GENERATORS=3 K6_CPUS=1 \
POLL=0 PRE_VUS=600 MAX_VUS=8000 GATE=redis \
RATES=2600 DURATION=60s STOCK=1000 \
OUT=/tmp/exp153 bash load-tests/run-hot-sku-coordinator.sh
```

- 재측정 가능: clean 상한 2,600/s, batch p95(2-instance 8.73ms, 2대 4 CPU 6.19ms), batch requests 134(단일 4 CPU) / 142(2대 각 2 CPU) / 148(2대 각 4 CPU), 2-instance CPU 판정, `RATES`만 바꾼 2,610~2,700/s 경계
- 3,000/s 4 generator는 `RATES=3000 GENERATORS=4`로 재측정
- 3부하 batch 명령: `python3 load-tests/batch-status-poller.py <compose-project> <run-dir> 90`
- poller `load-tests/batch-status-poller.py` 커밋, `batch-poll.json` 저장소 밖
- `WARMUP_STOCK`·`WARMUP_SETTLE` env harness 커밋
- 원자료 부재: `batch-poll.json`, `summary*.json`, `k6-window.txt`, `docker-stats.log`, `report.json` 미커밋
- delivery p95 50.58초(claim 20, 역사값)는 outbox `delivered_at - created_at` SQL 결과와 200 응답 sink fixture가 저장소 밖이라 수치 재계산 불가
- 3부하 수치(submit p95 5.8ms, batch p95 8.36ms, delivery p95 923.23ms)는 poller로 재실행 가능하나 batch-poll.json 원자료는 저장소 밖
- 등급 근거: 2-load와 4gen 경계는 커밋된 하네스로 조건·판정 재현 가능(B). 3부하는 batch poller 스크립트와 원자료가 저장소에 없어 clone에서 재현 불가(C)

### 예약 webhook jitter와 retry budget

등급: B+

실험: [EXP-154](EXP-154-webhook-jitter-and-retry-budget.md)

근거: 구현 `ReservationWebhookScheduler`(full jitter, `max(1, ceil(claimed×0.1))` budget, 초과 `defer`), `ReservationWebhookOutboxRepository.defer`, 단위 테스트 `ReservationWebhookSchedulerTest`. 하네스는 EXP-153과 같고 `WEBHOOK_RETRY_BUDGET_RATIO`(기본 0.1)와 `CALLBACK_URL`을 쓴다

```sh
# clean sink-200, claim 200
CALLBACK_URL=http://webhook-sink/notify \
APP_REPLICAS=1 APP_CPUS=4 GENERATORS=2 K6_CPUS=1 \
POLL=0 PRE_VUS=600 MAX_VUS=8000 GATE=redis \
RATES=2000 DURATION=60s STOCK=1000 WEBHOOK_RETRY_BUDGET_RATIO=0.1 \
OUT=/tmp/exp154-clean bash load-tests/run-hot-sku-coordinator.sh
```

- fault: 같은 명령에서 sink가 측정 창 첫 1,000 요청에 500을 반환하게 하고 `OUT=/tmp/exp154-fault`
- DEAD: `STOCK=100 WEBHOOK_RETRY_BUDGET_RATIO=1.0`, sink 첫 2,000 요청 500
- 기본 budget DEAD: `STOCK=10`, 비율 미설정
- 재측정 가능: clean p95 1.235초, fault p95 7.717초, budget 초과 defer 900건, DEAD 100건 attempts 8, 기본 budget 0.1·stock 10에서 첫 생성부터 마지막 DEAD 예약까지 129.0초이며 jitter와 DEAD 전이는 단위 테스트로 검증
- 원자료 부재: jitter 표본, retry/defer/dead 로그, outbox delivery 행, sink 500 순서 fixture, `report.json` 미커밋. 절대 지연과 jitter 분포는 수치 재계산 불가
- batch poller 의존 없음: EXP-154 명령은 3부하 batch 미사용
- `run-hot-sku-coordinator.sh`의 `WARMUP_STOCK`·`WARMUP_SETTLE`과 `load-tests/batch-status-poller.py`는 이 경로에 불필요
- full jitter, budget, DEAD 로직은 커밋된 `ReservationWebhookScheduler`에 있고 작업 트리의 lease, scheduler 변경은 이 실험 범위 밖
- 등급 근거: 구동 스크립트, 환경 변수, 코드, 단위 테스트가 저장소에 있어 재측정 경로 문서화(B+). 원자료와 sink fixture 부재로 수치 재계산은 불가(등급 유지)

## 감사에서 고친 것(2026-12-01)

- EXP-054의 `com.atlas.order.service.CartCheckoutAllocationPolicyTest` → `com.atlas.order.service.impl.CartCheckoutAllocationPolicyTest`(실제 선언 패키지)
- 2026-12-01: EXP-115의 판매자 락 안 환불 분개 구동기를 [`load-tests/settlement/ledger-driver/`](../../load-tests/settlement/ledger-driver/README.md)로 다시 써서 392k 판매자에서 before/after 방향, 버퍼 수 측정([EXP-144](EXP-144-exp-115-ledger-driver-rewrite-and-392k-direction.md)). 9.7M 값은 `추가 검증`(재측정 경로는 EXP-144에 기록)
- EXP-117 C4 하네스의 저장소 이관과 경로의 환경 변수화
  - 실행 명령은 `load-tests/replication/README.md` 참조
  - 2026-12-01 감사에서 재측정 `추가 검증`(재측정 경로는 EXP-117에 기록)
- EXP-051의 조건으로 `load-tests/login-herd.js` 재작성, EXP-051에서 링크. **2026-12-01 감사 실행은 `설계상 제외`(정적 감사 범위)**, 문서에 없는 값은 스크립트의 `ASSUMPTIONS`에 기록
- 2026-12-01: EXP-118 하네스 8개를 [`load-tests/multi-instance/auth/`](../../load-tests/multi-instance/auth/README.md)로 이관
  - 하드코딩 경로를 `ATLAS_REPO` / `ATLAS_MIA_OUT`로 변경, 앱 기동, DB 준비(`app.sh` / `paypal.env`)와 `cpu.py`는 미이관
  - **2026-12-01 감사 실행은 `설계상 제외`(정적 감사 범위)**
- 2026-12-01: EXP-123 / EXP-126 변형 SQL(A0/A1/A1F/A2/B1000)과 `bench.sql`을 [`load-tests/catalog-search/variants/`](../../load-tests/catalog-search/variants/README.md)로 이관하고, 현재 S를 `extract-S.py`로 추출해 `S.sql`로 고정. 측정 fixture, 등록 스크립트는 이관 범위 밖
- 2026-12-01: EXP-091, EXP-100 행에 #836의 `none` 모드 재시도 0/108과 미재현 원인 구분 반영. 등급은 B 유지

## 남은 격차와 가장 작은 수정

### 우선 1 (3~4시간)

격차: EXP-115 9.7M의 시간 값(937.6 ms)은 호스트, 계획, 캐시에 민감해 같은 값으로 미재현(이 호스트 263~614 ms)

읽는 양(버퍼)과 방향은 재현

가장 작은 수정: 배경 분개 mix(checkout, refund, payout)를 EXP-114와 동일하게 만들어 원 표, 계획 일치

### 우선 2 (1시간)

격차: EXP-051 시나리오는 재작성했지만 실행은 `추가 검증`(EXP-051), 원자료 부재

가장 작은 수정: 같은 조건에서 한 번 실행해 k6 summary JSON 기록, 표와 일치 여부 비교

### 우선 3 (1시간)

격차: EXP-118 실행에 필요한 `app.sh`, `paypal.env`, `cpu.py`가 저장소에 부재

가장 작은 수정: 세 파일을 `load-tests/multi-instance/auth/`로 이관, 내부 경로를 `ATLAS_MIA_OUT`로 변경

### 우선 4 (10분)

격차: Kafka 260,925 분모 재계산 불가, `real` 모드 구동 스크립트도 부재

가장 작은 수정: 재현 가능한 `13/179 vs 0/179`만 주장, 260,925 제외

### 우선 5 (1시간)

격차: EXP-126 질의 fixture(`fixture-load.sql`)와 `bench_variant` 등록 스크립트 부재

가장 작은 수정: 두 파일을 `load-tests/catalog-search/variants/`로 이관, README 명령의 실행 가능화

## 한계

- 정적 확인이라 "명령이 실제로 성공하는지"는 `설계상 제외`(실행 확인은 각 실험 경로). EXP-054의 오류는 패키지 선언으로 확정
- 2026-12-01 이관본은 `python3 -m py_compile`로 문법만 확인, Docker, 앱, DB가 필요한 실행은 `설계상 제외`(Docker, 앱, DB 필요, 이 감사 범위 밖)
- 외부 이슈, PR 링크는 `설계상 제외`(외부 접근 범위 밖). 이 감사에서 확인한 상대 경로 링크에는 dead link 부재
- 수치가 없는 B등급은 "다시 잴 수 있다"는 뜻이지 "같은 값이 나온다"는 보장 밖

## 검증 상태

- 재현 등급: `계산`(정적 판정, 저장소 / 이력 확인)
- 실행 검증: `설계상 제외`(정적 감사 범위, 실행은 각 실험 경로)
- EXP-115 9.7M 시간 값: `추가 검증`(EXP-144, 호스트 / 캐시 민감)
- EXP-153 / EXP-154 등급: `계산`(정적 판정, 하네스, 구현, 단위 테스트 확인). EXP-153은 `B(2-load·4gen) / C(3-load)`로 분리, EXP-154는 B+
- EXP-153 / EXP-154 원자료: `추가 검증`(sink fixture와 report, jitter, outbox 원자료 미커밋, 재측정은 각 실험 명령)
- EXP-153 3부하: `측정`(`load-tests/batch-status-poller.py` 커밋, `batch-poll.json`은 저장소 밖)
- EXP-051 / EXP-118 실행: `추가 검증`(EXP-051, EXP-118)
- Kafka 260,925 분모: `설계상 제외`(원 스크립트 이력 부재, 주장은 13/179만)
- 외부 링크: `설계상 제외`(외부 접근 범위 밖, 상대 링크 검사 완료)
