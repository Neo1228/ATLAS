# EXP-187: 규모·cold cache와 V39 쓰기 비용

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md), rate `N/A`, VU `1 / 8 / 32`, S/P `-`

- 상태: ✓ 완료 — 사전 등록(측정 0건) 후 3M·10M과 pgbench 3 cell 측정, V39 유지와 drift scan 키 구간 batch 적용
- 날짜: 2026-12-10
- 관련:
  - [#1231](https://github.com/Neo1228/ATLAS/issues/1231)
  - [EXP-178](EXP-178-hot-table-query-plans-at-scale.md), [ADR-0161](../02-decisions/adr/ADR-0161-keyset-row-comparison-and-refund-partial-indexes.md)
  - [EXP-179](EXP-179-refund-money-invariants.md)(V40 환불 합계 trigger)

## 문제

- EXP-178(PR #1221)의 한계 두 가지가 정량 결과 없는 상태
  - 3M 주문까지만 측정했고 10M 적재 0건, 측정은 warm cache(`read=0`)뿐이라 cold 디스크 I/O 측정 0건
  - V39 부분 인덱스 2개의 쓰기 비용은 호스트 부하에 묻혀(3 run, run 사이 최대 2배) "관측 가능한 차이 없음"에 그침
- 사용자 영향
  - 판매자 콘솔 목록, 환불 sweep, metrics scrape가 큰 표에서도 상수 비용인지 모름
  - reconciliation drift scan(`ReconciliationFindingScheduler`, 5분 주기, 기본 비활성)은 3M에서 6.1초로 행 수에 선형이었고, 이 규모에서 얼마까지 가는지 모름
  - 환불 쓰기 경로(결제 확정 뒤 모든 환불)가 인덱스 2개 때문에 느려지는지 모름

### 사전 등록 시점에 알고 있던 것

- EXP-178 3M 값(buffer): Q1 `ROW` 9–10, Q2 목록 750, Q3 sweep limit 100 97 / limit 500 306, 게이지 PENDING, UNKNOWN, FAILED 각 3과 oldest 3, drift scan 6,141.8 ms(run1 4,326.8) / 166,075 buffer
- 코드 사실(`origin/main` 7ba314b9)
  - `ReconciliationFindingRepository.findDrifts`의 `UNION ALL` 문장 하나를 `ReconciliationFindingService.scan`이 `@Transactional` 안에서 실행
  - 앱 데이터소스 URL의 기본 옵션은 `statement_timeout=30000`(`application.yml`). 30초를 넘는 drift 문장은 결과 없이 실패
  - 환불 쓰기 SQL: `PaymentRefundRepository.reserve`(INSERT PENDING), `updateResult`(`refund_state`, `provider_refund_id`, `provider_status`, `updated_at` 갱신), `OrderRefundRepository.insertRequest`, `linkPaymentOperation`, `updatePaymentStatus`
  - V40의 `payment_refund_operation_within_capture`는 INSERT마다 커밋 직전에 `payment_attempt` 행의 `FOR NO KEY UPDATE` 잠금과 환불 합계 재조회가 선행
  - `payment_refund_operation`의 기존 인덱스: 기본 키, `(attempt_id, idempotency_key)`, `provider_refund_id`(유일), `provider_request_id`(유일), `(capture_id, created_at)`. `order_refund_request`: 기본 키, `(order_id, idempotency_key)`, `payment_refund_operation_id`(유일), `(payment_refund_status, order_id)`, `order_id`
- 이 실험의 측정 run, 하네스 smoke, pilot은 0건. 10M 적재 크기와 시간은 추정(3M 적재 9분 18초, 3M 표 합계 약 6GB)이고 적재 자체는 측정이 아니라 준비

## 환경과 게이트

| 항목 | 값 |
|---|---|
| 호스트 | macOS arm64 노트북, Colima VM 10 vCPU / 13GiB, Docker 디스크 여유 36GiB(시작 시점) |
| DB | Docker `postgres:18.6`(공식 이미지), `shared_buffers=1GB`, `work_mem=4MB`, `random_page_cost=1.1`, `track_io_timing=on`, JIT 기본 on |
| 스키마 | 저장소의 실제 Flyway V1–V40을 `flyway/flyway:11` 컨테이너로 적용 |
| Part 1 컨테이너 | CPU 2(EXP-178과 같음), 적재 중에만 CPU 6 |
| Part 2 컨테이너 | CPU 6, pgbench는 같은 컨테이너 안(이미지 포함), 팔에 무관하게 같은 배치 |
| aiops 컨테이너 | 0개(측정 전 정지, 측정 중 재시작 0건) |
| 게이트 | run 시작 시 VM load1 < 4, host load1 < 12, aiops 0개. 끝 시 VM load1 ≤ 8이 아니면 폐기하고 같은 자리에 다시 실행 |
| 잠금 | 모든 timed run은 `measure-lock.sh`를 보유하고 시작/끝의 VM load1, host load1, aiops 개수를 기록 |
| 호스트 load1 | GUI 앱(Aside, Alt)으로 약 4–9로 부풀려 있고 VM은 약 0.1–1.3. 호스트 값은 공변량으로만 기록 |

## Part 1: 규모와 cold cache

### 데이터

- EXP-178과 같은 생성기: 주문 번호 i의 순수 함수(`seed.rnd`, `seed.ts`, `seed.tuuid`), 판매자 20,000명(r³ 편중), 구매자 2,000,000명(r² 편중), cart 70%, 상태 PAID 약 87%, 환불은 PAID의 3%와 CANCELLED 전부
- 적재 표 6개: 질의 4개와 drift scan이 읽는 `buyer_checkout`, `purchase_order`, `payment_attempt`, `settlement_journal`, `order_refund_request`, `payment_refund_operation`
  - 읽지 않는 표(`order_item`, `order_shipment*`, `order_return`, `domain_audit_event`, `admission_ticket`)는 제외. EXP-178 3M은 9개 표라 buffer는 같고 디스크 총량과 page cache 경쟁이 다름(한계)
- 시나리오 행: EXP-178과 같은 `INVENTORY_CLAIM_PENDING` checkout 100건(그중 40건에 claim-rejected 환불: PENDING 20, UNKNOWN 10, COMPLETED 10)
- 규모 두 점을 같은 DB에서 연속 측정: 앞 번호부터 3M 적재 → 측정 → 3M에서 목표까지 추가 적재 → 측정(같은 조건 비교, EXP-178 값의 재현 확인 포함)
- 목표 규모 10M(`purchase_order` 10,000,100). 청크(1M)마다 Docker 디스크 여유 ≥ 10GiB 검사, 못 채우면 도달한 최대 규모를 사용하고 사실과 이유를 결과에 기록(환산은 도달한 값 기준)
- 적재 중에는 보조 인덱스를 지우고(기본 키·유일 제약 유지), 끝나면 저장해 둔 정의로 다시 만든 뒤 `VACUUM (ANALYZE)`
- 두 규모 모두 V39 인덱스 포함 V1–V40의 모든 인덱스가 있는 상태로 측정

### 측정 대상

| ID | 질의(저장소 문장) | 3M 기준값(EXP-178, buffer) |
|---|---|---:|
| Q1 | 판매자 주문 다음 쪽 `findSellerOrdersBefore` 튜플 비교, 1위 판매자, cursor 100, 1,000, 10,000, 중간 | 10, 9, 9, 10 |
| Q2 | claim 보상 대기 목록 `findPendingClaimCompensations`(limit 100) | 750 |
| Q3 | 환불 sweep `listPendingForProviderReconciliation` limit 100 / limit 500 첫 쪽 | 97 / 306 |
| Q4 | claim-rejected 게이지 `countClaimRejectedByPaymentStatus`(PENDING, UNKNOWN, FAILED)와 `oldestClaimRejectedPendingAt` | 3, 3, 3, 3 |
| D | drift scan `findDrifts`(저장소 상수에서 추출해 그대로 실행) | 166,075 / 6,141.8 ms |

- Q4 게이지는 `CheckoutFinalizationScheduler`가 등록한 PENDING, UNKNOWN, FAILED 세 상태와 oldest만 계산. COMPLETED count는 앱이 쓰지 않으므로 참고값(3M 10)이며 판정 제외
- 문장은 저장소 `*.java`의 텍스트 블록을 하네스가 추출해 `?`에 값을 채워 사용(복사본 0건). Q1은 JPQL이라 같은 의미의 SQL(`(created_at, order_id) < (…)`)

### warm 측정

- `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)`을 질의마다 warm-up 1회 버리고 5회 실행, 실행 시간 중앙값과 `shared hit`/`read` buffer, I/O timing
- drift scan(D)은 규모당 warm-up 1 + 5회

### cold 측정

- 한 cold 표본 = 컨테이너 재시작 → VM `sync; echo 3 > /proc/sys/vm/drop_caches` → 새 연결에서 질의 1개를 첫 실행으로 `EXPLAIN (ANALYZE, BUFFERS)` 1회
- 질의마다 5표본(질의 사이 캐시 공유 0건), 중앙값 보고. 규모마다 같은 방법
- cold 확인 기준: 표본의 `shared read` > 0과 `I/O Timings: shared read` > 0. 아니면 표본 폐기
- 한계(등록): 비우는 대상은 VM 게스트 page cache뿐이고 macOS 호스트의 디스크 이미지 캐시는 대상 밖(`purge`는 sudo 필요, 가능 여부는 결과에 기록). "cold"는 게스트 기준

### 가설과 예측(Part 1, 측정 전 수치 고정)

| 번호 | 가설 | 수치 예측(반증 조건) |
|---|---|---|
| H-a | 고정 질의 4개는 규모가 3.3배가 돼도 읽는 양이 평평(keyset과 부분 인덱스의 성질) | 10M의 buffer(`hit+read`)가 3M 재측정값의 2배 이하. 상한: Q1 ≤ 20, Q2 ≤ 1,500, Q3 limit 100 ≤ 194, limit 500 ≤ 612, Q4 각 ≤ 6. 한 값이라도 초과하면 반증 |
| H-b | drift scan은 규모에 선형, cold는 warm보다 3배 이상 느림 | (b1) 10M/3M의 warm 중앙값 시간비와 buffer비가 규모비(10M 환산 3.33)의 ±30%(2.33–4.33). (b2) cold 중앙값 ≥ 3 × warm 중앙값 |
| H-c | 고정 질의 4개의 cold p50이 이 디스크에서 50ms 미만 | Q1, Q2, Q3(limit 500), Q4 네 질의의 cold 5표본 중앙값 실행 시간이 전부 < 50ms |
| H-d | 앱의 `statement_timeout=30000`에서 drift scan이 10M에서 완료되는지 | `SET statement_timeout=30000`에서 warm 5회 전부 완료, cold는 완료 비율을 보고(예측 아래) |

예측 근거와 내 사전 추정(결과 확인 전 고정)

- H-a 예측값
  - Q1: B-tree 깊이가 3M, 10M 모두 3단계(팬아웃 수백)라 약 10 buffer
  - Q2: checkout 100건 × 약 7.5 buffer로 750 근처(상한 1,500)
  - Q3 limit 500: 3M은 대기 행 312건뿐이라 306, 10M은 대기 행 약 1,000건이라 LIMIT 500에서 멈춰 약 505 buffer(1.65배, 상한 근접). limit 100은 약 100
  - Q4: 인덱스 전용 3
  - 추정 확신도 85%(높음), 가장 위험한 값은 Q3 limit 500
- H-b1: 세 문장 모두 표 전체를 한 번 읽으므로 buffer는 행 수에 비례(3.33±5%). 시간은 10M에서 hash spill이 커지면 비선형 가능, 예측 14–26초(3M 6.1초 기준)
  - 추정 확신도: 중간(65%)
- H-b2: 이 scan은 디스크 대역폭이 아니라 CPU와 hash 처리(3M에서 166,075 buffer ≈ 1.3GB를 6.1초, 약 210MB/s)가 병목이고 순차 읽기는 NVMe에서 1GB/s 이상이라 cold/warm 비는 1.2–2.5배로 예상. 과제가 부여한 가설 ≥ 3배는 지지되지 않을 가능성이 큼
  - 추정 확신도: ≥ 3배일 확률 30%(낮음)
- H-c: Q1과 Q4는 3–10 buffer라 각 1–5ms로 통과. Q2(약 400개 무작위 페이지)와 Q3(약 500개 흩어진 heap 방문)는 페이지당 0.05–0.15ms(호스트 캐시 적중 포함)로 20–80ms라 50ms 경계 근처
  - 추정 확신도: 전부 통과할 확률 40%(낮음), 위험 질의는 Q2와 Q3
- H-d: warm 10M 예측 14–26초 < 30초, cold는 경계. 완료 비율은 warm 5/5, cold 2–5/5로 예측(확신도 낮음)

### drift scan 판정 규칙 (측정 전 고정)

| 조건(10M, `statement_timeout=30000`) | 결정 |
|---|---|
| warm과 cold 중앙값이 둘 다 ≤ 24초(timeout의 80%)이고 모든 run이 완료 | scanner 기본 비활성 유지가 충분한 보호. 문서에 환산 한계 규모 `N* = 현 규모 × 30초 / cold 중앙값`을 적고 `N* × 0.5`를 재검토 조건으로 기록. 코드 변경 0건 |
| 하나라도 > 24초 또는 timeout 1건 이상 | 대안 두 개를 같은 DB·같은 프로토콜(warm 1+5, cold 5)로 비교한 뒤 선택 |

- 대안 A1: `payment_attempt (attempt_id) WHERE state='CAPTURED' AND order_id IS NOT NULL` 부분 인덱스(EXP-178 3M에서 39% 감소), 큰 쓰기 표의 인덱스 증가라 채택 전제는 같은 pgbench 방식의 쓰기 비용 측정
- 대안 A2: 키 범위 batch, 세 문장을 `attempt_id`와 `journal_id` 구간(기본 100,000행)별 별도 문장으로 반복(쓰기 비용 0건, 문장당 시간 제한)
- 선택 기준: (1) cold에서 문장 하나의 최대 시간 ≤ 10초(timeout 1/3), (2) 10M 전체 scan 합이 현재 문장 이하의 1.5배, (3) 결과 집합(검출 건수)이 현재와 같음, (4) 쓰기 비용이 필요하면 Part 2 기준(TPS ≥ 0.95)을 만족. 모두 만족하는 쪽 중 변경 범위가 작은 쪽(A2 우선)
- 선택한 대안이 코드 변경이면 Flyway(V41+, 롤백 스크립트) 또는 repository 수정과 회귀 테스트(`HotTableReadPathIntegrationTest` 확장)를 따로 커밋

### 고정 질의 판정 규칙

- H-a 반증 질의가 있으면 pev2 plan으로 원인을 진단하고, 원인이 인덱스·질의 형태이고 대안이 같은 규모에서 buffer를 상한 이하로 만들 때만 V41+로 고침. 아니면 음의 결과로 기록
- H-c 반증은 코드 변경 사유가 아님: 질의 하나의 cold p50이 50ms를 넘더라도 buffer가 H-a 상한 이하면 디스크 특성으로 기록하고 변경 0건

## Part 2: V39 부분 인덱스의 쓰기 비용

### 질문과 조건

- 질문: `payment_refund_operation_pending_idx`와 `order_refund_request_claim_rejected_idx`가 환불 쓰기 처리량, 지연, WAL, HOT update를 얼마나 바꾸는가
- 조건 A: V39 인덱스 2개 보유(`main` 상태)
- 조건 B: 두 인덱스 제거(V38 이전과 같은 쓰기 구조)
- 같은 DB(Part 1의 10M 규모 표를 그대로 사용), 같은 컨테이너·설정. 조건 전환은 run 사이에 두 인덱스를 `DROP INDEX`/`CREATE INDEX`(비동시)로 바꿈
- 순서: 셀(워크로드 × 동시성)마다 `A,B,B,A,A,B,B,A,A,B`(조건당 n=5, 인접한 두 run이 한 쌍). 순서는 측정 전 고정, 변경 0건
- run 사이 위생: bench 행 삭제 → 두 표 `VACUUM (ANALYZE)` → `CHECKPOINT` → 조건 전환 → 통계 기준값 기록. 각 run은 `pgbench -M prepared -T 60`

### 워크로드

환불 행은 pgbench pool 표 `bench_pool(k, attempt_id, order_id, seller_id, capture_id)`(CAPTURED 결제 중 환불 없는 200,000건)에서 `random(1, 200000)`으로 고르고 모든 문장은 한 트랜잭션(`BEGIN … END`, `synchronous_commit` 기본 on). bench 행은 `amount_won = 1`로 표시해 정리

| ID | 트랜잭션 | V39 인덱스 접촉 |
|---|---|---|
| W-A 일반 환불 | pool 조회 → `payment_refund_operation` INSERT(PENDING) → `order_refund_request` INSERT(PENDING, 일반 key) → `payment_refund_operation_id` 연결 UPDATE → `payment_refund_operation` UPDATE(`COMPLETED`, `provider_refund_id`, `provider_status`) → `order_refund_request.payment_refund_status` UPDATE | pending 인덱스 항목 1개 추가 |
| W-B claim-rejected 폭주 | W-A와 같되 두 표의 key가 `claim-rejected:<uuid>` | 두 인덱스 모두 항목 추가 |
| W-C HOT 탐침 | pool 조회 → `payment_refund_operation` INSERT(PENDING) → 같은 행의 `refund_state`만 `UNKNOWN`으로 UPDATE(`provider_refund_id` 불변) | pending 인덱스 조건 열 갱신 |

- 트리거(V40)와 FK는 켠 상태(실제 경로와 같음). 이 비용은 두 조건 공통이라 인덱스 비용을 희석하므로 희석 정도(트랜잭션당 총 WAL 대비 인덱스 항목 WAL)를 함께 보고
- 셀: W-A × 동시성 8, 32, W-B × 8, 32, W-C × 8(총 5셀 × 10 run = 50 run, run당 60초)
- 호스트 시간 예산: 약 100–120분. 초과 시 W-C를 먼저 포기하고 범위 밖 결정으로 기록

### 측정 항목

- pgbench: TPS(연결 시간 제외), 평균 지연, p95 지연(트랜잭션 로그), 실패 건수
- `pg_stat_wal.wal_bytes` run 전후 차이 ÷ 완료 트랜잭션 = WAL bytes/tx, `wal_fpi`, checkpoint 건수
- `pg_stat_user_tables`: 두 표의 `n_tup_ins`, `n_tup_upd`, `n_tup_hot_upd` run 전후 차이
- 인덱스 크기: 10M 시작 시 두 인덱스의 `pg_relation_size`, run 직후 크기
- 대기: pg_stat_activity의 `wait_event_type` 표본(1초 간격)으로 Lock/IO/LWLock 비중
- 같은 지표를 Prometheus(postgres-exporter)로 수집해 Grafana 패널로 캡처(관측 계획 절)

### 가설과 예측(Part 2, 측정 전 수치 고정)

| 번호 | 가설 | 수치 예측(반증 조건) |
|---|---|---|
| H-w1 | 쓰기 TPS 비용 ≤ 5% | W-A, W-B, 동시성 8과 32의 네 셀 모두 TPS 중앙값비 A/B ≥ 0.95. 반증은 비 < 0.95이면서 5쌍 중 4쌍 이상에서 A < B |
| H-w2 | WAL bytes/tx 증가 ≤ 5%(W-A), ≤ 8%(W-B) | 중앙값 A/B ≤ 1.05(W-A), ≤ 1.08(W-B) |
| H-w3 | p95 지연 증가 ≤ 10% | p95 중앙값 A/B ≤ 1.10(네 셀) |
| H-w4 | W-A, W-B의 UPDATE는 두 조건 모두 HOT 아님(이미 인덱스 열을 바꿈). W-C는 B에서 HOT 가능, A에서 불가 | W-A, W-B: 표별 `n_tup_hot_upd/n_tup_upd`가 조건 사이 2%p 이내. W-C: HOT 비율 B ≥ 50%, A ≤ 1% |
| H-w5 | 인덱스 크기가 작게 유지 | 10M 시작 시 pending ≤ 400kB, claim-rejected ≤ 1MB, run 직후(bench 행 포함) 각 ≤ 20MB |

예측 근거(코드와 스키마 읽기, 측정 전)

- H-w1, H-w2: 트랜잭션당 새 인덱스 항목은 W-A 1개(pending), W-B 2개
  - 항목 하나의 WAL 약 70–150B, 트랜잭션 전체는 인덱스 5–9개의 항목과 heap 갱신 4건, V40 트리거의 attempt 잠금(WAL 포함)으로 수 kB
  - 증가율 예측: W-A 약 2–3%, W-B 약 3–5%
  - 추정 확신도: 중간(70%). 가장 위험한 값은 W-B WAL ≤ 8%와 동시성 32의 TPS(락 경합 변동)
- H-w4 근거
  - `updateResult`가 `provider_refund_id`(유일 인덱스 열)를 NULL에서 값으로 바꾸고 `updatePaymentStatus`는 `payment_refund_status`(기존 인덱스 열)를 바꾸므로, V39가 없어도 이 UPDATE들은 이미 HOT 아님
  - `refund_state`는 V39 pending 인덱스의 WHERE 조건 열이고 PostgreSQL은 조건 열 갱신을 행의 조건 충족 여부와 무관하게 열 단위로 HOT 차단 열로 취급
  - 따라서 HOT 손실은 `provider_refund_id`가 불변인 상태 전이(PENDING → UNKNOWN, FAILED)에 한정
  - 이 경로는 시드 기준 환불의 약 2.2%(UNKNOWN 0.17%, FAILED 2%)이고 운영에서는 provider 장애 때
  - 표 page가 fillfactor 100으로 가득 차면 B에서도 HOT 실패 가능, 그래서 W-C는 방금 INSERT한 행(같은 page에 여유)만 UPDATE
  - 추정 확신도 85%(높음)
- H-w5: 3M에서 32kB, 80kB였고 대기·claim-rejected 행이 규모에 비례해 약 3.3배(100kB, 270kB 예상)

### 판정 규칙 (측정 전 고정)

| 조건 | 결정 |
|---|---|
| H-w1(W-A와 W-B 네 셀 모두) 만족, H-w2·w3 만족 | V39 유지. HOT 손실은 W-C로 정량해 기록만 |
| H-w1 반증(어느 셀이든) | 두 인덱스를 각각 빼고(`A1: pending만`, `A2: claim-rejected만`) 같은 셀·프로토콜로 추가 측정해 비용 기여를 분리. 비용 > 5%인 인덱스의 읽기 이득(Part 1의 buffer 감소)과 비교 |
| H-w2 또는 H-w3만 반증 | 원인을 분해(인덱스 항목 수, FPI)하고 TPS가 통과하면 유지, 사유 기록 |
| W-C 손실이 크고 상태 전이 비율(약 2.2%) 가중 시 환불 처리량의 5% 이상 | pending 인덱스를 조건 열이 불변인 형태로 바꾸는 대안(예: 조건 없이 `refund_state` 선두 인덱스) 비교 |
| 읽기 이득이 쓰기 비용 초과 | V39 유지. 수정할 때만 V41+ migration, 롤백 스크립트, 회귀 테스트 |

- 오염 규칙: 게이트 위반, 끝 VM load1 > 8, pgbench 실패 트랜잭션 비율 > 0.5%, checkpoint가 팔마다 다르게 끼어든 run은 폐기하고 같은 순서 자리에 다시 실행(폐기 사실과 이유를 결과에 기록)
- 표기: 중앙값과 범위 병기, 신뢰구간 주장 0건, 예측과 다른 결과는 예측 수정 0건으로 "예측과 다름"

## 사전 등록 이탈 기록

| 번호 | 이탈 | 이유와 영향 |
|---|---|---|
| X1 | pgbench cell마다 폐기 전제의 warm-up run 1회(20초) 추가 | 5초 smoke run에서 DDL 직후 첫 run이 두 조건 모두 느림, 기록 제외 run이라 순서와 n=5 불변 |
| X2 | Part 1 drift scan 10M warm 블록 1회 측정 뒤 같은 조건의 반복 블록 `s10m-r2` 추가 | 첫 블록 5회가 60.0, 44.1, 22.2, 18.1, 18.0초로 단조 감소, 게이트(VM load1 끝 3.8) 통과라 부하 탓 아님. 원인 미확정(OS page cache 충전 추정). 두 블록 모두 보고, 대체 0건 |
| X3 | H-d는 `statement_timeout=300s`로 측정하고 실행 시간 < 30초 여부로 완료 판정 | 취소되면 시간 자료 소실. 판정은 취소 여부와 동일(실행 시간이 상한) |
| X4 | cold 표본은 일부 질의만(Q1 cursor 1,000과 중간, Q4 FAILED와 oldest) | cold 표본 1개당 컨테이너 재시작 필요로 40표본 이내 제한. warm 값과 buffer는 전부 측정 |
| X5 | pgbench 폐기 규칙: 끝 VM load1 ≤ 8을 타 컨테이너 CPU 기준(시작 < 100%, 끝 < 150%)으로 대체 | 동시성 32에서는 bench 자신이 VM load1을 6–14까지 올려(첫 시도 cell 8 run 중 6건 폐기) 타 부하와 구분 불가. 첫 시도의 모든 run(폐기 포함)은 민감도 분석용으로 보관하고 cell을 처음부터 다시 실행 |
| X6 | measure-lock 보유 시간 초과 약 1분(05:18:30 만료 뒤 05:19:40까지 runner가 돌았고 직후 강제 종료) | W-A 동시성 32 cell의 마지막 run 한 건이 다른 에이전트의 보유 구간과 겹침. 그 run은 기록 대상 밖 |

## 결과 Part 1: 규모와 cold cache

### 적재

- 목표 10M 도달(`purchase_order` 10,000,100). 청크마다 디스크 여유 검사를 통과했고 적재 뒤 Docker 디스크 여유 17GiB(시작 36GiB, 다른 에이전트의 볼륨 사용분 포함)
- 시간: 0–3M 적재 4분, 3M–10M 적재 약 11분, 인덱스 재생성 2분 15초(컨테이너 CPU 6, 측정은 CPU 2)

| 표 | 3M 단계 | 10M 단계 |
|---|---:|---:|
| `purchase_order` | 3,000,100 | 10,000,100 |
| `payment_attempt` | 3,000,000 | 10,000,000 |
| `settlement_journal` | 2,907,415 | 9,690,445 |
| `order_refund_request` | 197,910 | 660,524 |
| `payment_refund_operation` | 197,870 | 660,484 |
| DB 크기(인덱스 포함) | 3.8GB | 13GB(`purchase_order` 4.5GB, `payment_attempt` 3.4GB, `settlement_journal` 2.8GB) |

- 게이트(Part 1): 3M 시작 VM load1 0.34, 10M warm 3.27→3.82, 10M cold 2.58→1.76, aiops 컨테이너 0개
  - 같은 VM에 다른 에이전트 컨테이너(`omig-*`, `saga-*`)가 있었으나 대기 수준
- 3M 단계 buffer는 EXP-178과 동일: Q1 8–12, Q2 749, Q3 97/306, 게이지 3, drift 검출 56건

### H-a 고정 질의 buffer(`hit + read`)

| 질의 | 3M 재측정 | 10M | 상한(2배) | 판정 |
|---|---:|---:|---:|---|
| Q1 cursor 100 / 1,000 / 10,000 / 중간 | 10 / 8 / 8 / 12 | 8 / 9 / 11 / 10 | 20 | ✓ |
| Q2 목록 limit 100 | 749 | 849 | 1,500 | ✓ |
| Q3 sweep limit 100 | 97 | 97 | 194 | ✓ |
| Q3 sweep limit 500 | 306 | 485 | 612 | ✓(1.58배, 예측 505) |
| Q4 PENDING / UNKNOWN / FAILED / oldest | 3 / 3 / 3 / 3 | 3 / 3 / 4 / 3 | 6 | ✓ |
| 참고: COMPLETED count(앱 미사용, 판정 제외) | 10 | 29 | - | 2.9배(claim-rejected COMPLETED 행 수에 비례) |

- **H-a 지지.** Q3 limit 500의 증가는 3M에서 대기 행이 312건뿐이라 전부 읽었고 10M에서는 500건에서 LIMIT이 멈춘 것(예측과 같은 설명)
- warm 실행 시간(중앙값, ms) 3M → 10M: Q1 0.04–0.05 → 0.09–0.15, Q2 0.29 → 0.64, Q3 limit 100 0.12 → 0.46, limit 500 0.31 → 1.95, Q4 0.04–0.05 → 0.05–0.09

### H-c cold 실행 시간(중앙값(범위) ms, 5표본)

| 질의 | 3M | 10M | 10M `read` buffer |
|---|---:|---:|---:|
| Q1 cursor 1,000 | 0.28 (0.26–2.18) | 0.44 (0.25–1.44) | 9 |
| Q1 cursor 중간 | 0.44 (0.40–1.33) | 0.40 (0.30–0.88) | 10 |
| Q2 목록 | 1.10 (0.68–1.84) | 0.95 (0.69–3.06) | 13(나머지 836은 같은 page 재방문 hit) |
| Q3 limit 100 | 6.39 (3.04–12.52) | 2.84 (2.43–71.02) | 97 |
| Q3 limit 500 | 46.31 (13.17–112.93) | 14.94 (14.02–47.40) | 485 |
| Q4 FAILED count | 0.25 (0.17–0.71) | 0.18 (0.17–0.54) | 4 |
| Q4 oldest | 0.17 (0.14–0.28) | 0.15 (0.11–0.41) | 3 |

- **H-c 지지**(10M 네 질의 p50 < 50ms, 최대 15ms). 예측(Q2·Q3 경계)과 달리 여유 큼
- 해석 한계: 3M의 Q3 limit 500(46ms)이 10M(15ms)보다 느린 원인은 buffer가 아니라 표본 흩어짐(13–113ms)
  - 호스트(macOS) 디스크 이미지 캐시는 대상 밖(`sudo -n true` 실패, `purge`는 암호 필요), 읽기 1회 0.03ms 수준(485회 14ms)
  - 실제 NVMe 무작위 읽기(0.1ms 안팎 가정, 미측정)면 Q3 limit 500은 50ms 근처 가능. 결론은 "게스트 cold" 기준

### H-b, H-d drift scan(단일 문장, 3 UNION ALL)

| 규모 | warm 중앙값(범위) ms | buffer | cold 중앙값(범위) ms | cold/warm | hash batches, temp 쓰기 block |
|---|---:|---:|---:|---:|---|
| 3M | 1,700 (1,507–2,277) | 166,757 | 4,679 (4,227–4,814) | 2.75 | 32, 46,419 |
| 10M 블록 1 | 22,222 (18,008–60,048) | 561,895 | 14,728 (13,702–25,213) | 0.66 | 128, 157,588 |
| 10M 반복 블록 `s10m-r2` | 10,859 (9,945–10,913) | 562,547 | 동일 | 1.36 | 128, 157,588 |

- (b1) buffer비 3.37배(2.33–4.33 안 ✓), 시간비는 cold 3.15배(✓), warm 6.4배(반복 블록)·13.1배(블록 1)로 범위 밖
  - 등록 기준이 시간과 buffer 둘 다를 요구하므로 **H-b1 반증**: 읽는 양 선형, warm 시간 초선형
  - 관찰: hash batch 32 → 128, temp 쓰기 3.4배, `payment_attempt`와 `settlement_journal`이 `shared_buffers` 1GB 초과로 `read` 538,438 block(약 4.2GB). 인과 분리 0건
- (b2) cold ≥ 3배 warm: 3M 2.75배, 10M 0.66–1.36배. **H-b2 반증**(예측 1.2–2.5배와 같은 방향): drift scan은 디스크가 아니라 hash·CPU 병목
- 3M warm 1.7초는 EXP-178의 6.1초(호스트 load1 4–13, buffer 동일)와 3.6배 차이. EXP-178 시간은 호스트 부하 값
  - 내 예측 14–26초는 3M 기준값(6.1초)이 틀려 어긋남. 10M 반복 블록 실측 10.9초
- H-d(`statement_timeout=30000`, 실행 시간 < 30초면 완료, 이탈 X3): warm 블록 1은 3/5 완료(60.0, 44.1초가 취소 대상), 반복 블록 5/5, cold 5/5(최대 25.2초)
  - **warm 5/5 예측은 블록 1에서 반증, 반복 블록에서 충족.** 30초 한도와의 거리는 비안정

### drift scan 결정 (판정 규칙 적용)

- 규칙의 "하나라도 > 24초"에 해당(warm 블록 1의 60.0, 44.1초, cold 최대 25.2초) → 대안 비교 실행
- 같은 10M DB, 같은 프로토콜(warm 1+5, cold 5), 결과 건수 152건으로 현행과 동일

| 안 | warm 중앙값 ms | cold 중앙값(범위) ms | cold 문장 하나의 최대 ms | 쓰기 비용 |
|---|---:|---:|---:|---|
| 현행 단일 문장 | 10,859 | 14,728 (13,702–25,213) | 14,728 | 0 |
| A1 `payment_attempt` 부분 인덱스 | 6,780 (6,462–6,972) | 9,237 (8,648–9,792) | 9,237 | 미측정(채택하려면 필요) |
| A2 키 구간 batch(100,000행) | 11,592 (11,434–12,827) | 15,354 (15,112–16,718) | 563 | 0 |

- 선택 기준 대조: A2는 (1) 문장 하나 ≤ 10초(최대 0.56초), (2) 합계 ≤ 현행 1.5배(1.07배 warm, 1.04배 cold), (3) 결과 같음, (4) 쓰기 비용 0 모두 만족. A1은 (4)를 측정하지 않아 채택 불가
- **결정: A2 적용.** 총 시간은 줄지 않고(그래서 스캔 비용은 그대로 선형) 문장당 시간을 규모와 무관하게 묶어 30초 한도 절벽을 없앰. `ReconciliationFindingRepository.findDrifts`를 `refund_id`, `attempt_id`, `journal_id` 키 구간 100,000행 batch로 변경(Flyway 변경 0건, 롤백은 코드 되돌리기)
- scanner 기본 비활성(`atlas.reconciliation.scanner.enabled=false`)은 유지: 켜면 10M에서 5분마다 코어 1개로 약 12–15초(약 4–5%)를 쓰고 규모에 선형이라 운영자가 켜는 선택으로 둠. 결정 대안 비교는 위 표

## 결과 Part 2: V39 부분 인덱스의 쓰기 비용

### 조건

- 같은 10M DB(Part 1 그대로), 컨테이너 CPU 6, 조건 A(V39 인덱스 2개, `main` 상태)와 B(둘 다 DROP)를 run 사이에 전환
- `pgbench -M prepared -T 60`, `synchronous_commit=on`, 자동 vacuum은 두 표에서 꺼 둠, run 사이 bench 행 삭제 + `VACUUM (ANALYZE)` + `CHECKPOINT`
- 폐기 규칙은 사전 등록 이탈 X5(타 컨테이너 CPU): W-A 동시성 8, W-B 동시성 8·32 세 cell 모두 폐기 0건. W-A 동시성 32는 두 번째 시도의 착수 전에 lock 시간이 끝나(부모의 잠금 순번 조정, X6) 측정 0건
- VM load1은 동시성 8에서 1.9–5.6, 32에서 7.9–13.6(32 client가 만드는 값 자체). 타 컨테이너 CPU는 시작 < 100%, 끝 < 150%
- pool 185,163행(CAPTURED 결제 중 환불 없는 주문), run당 135,000–240,000 트랜잭션

### 측정

| 워크로드 | 동시성 | 조건 | TPS 중앙값(범위) | p95 ms 중앙값(범위) | WAL B/tx 중앙값 | FPI/tx | HOT% `payment_refund_operation` |
|---|---|---:|---:|---|---:|---:|---:|
| W-A 일반 환불 | 8 | A | 3,912 (2,733–3,931) | 4.06 (3.91–8.38) | 18,821 | 2.29 | 0 |
| W-A 일반 환불 | 8 | B | 3,946 (3,512–4,002) | 4.38 (3.85–5.63) | 18,433 | 2.28 | 0 |
| W-B claim 폭주 | 8 | A | 2,573 (2,259–2,755) | 9.37 (8.40–10.65) | 18,772 | 2.38 | 0 |
| W-B claim 폭주 | 8 | B | 2,566 (2,324–2,837) | 9.29 (8.11–10.03) | 18,108 | 2.33 | 0 |
| W-B claim 폭주 | 32 | A | 3,745 (3,046–3,921) | 26.06 (24.98–27.07) | 19,663 | 2.47 | 0 |
| W-B claim 폭주 | 32 | B | 3,847 (2,634–3,985) | 25.45 (24.44–31.86) | 18,976 | 2.41 | 0 |

| cell | TPS A/B | p95 A/B | WAL A/B | A가 B보다 느린 쌍 |
|---|---:|---:|---:|---:|
| W-A c=8 | 0.991 | 0.927 | 1.021 | 4/5 |
| W-B c=8 | 1.003 | 1.009 | 1.037 | 3/5 |
| W-B c=32 | 0.974 | 1.024 | 1.036 | 2/5 |
| W-A c=32 | 측정 0건 | - | - | - |

### 가설 판정

| 가설 | 예측 | 결과 | 판정 |
|---|---|---|---|
| H-w1 TPS 비용 ≤ 5% | 네 셀 모두 A/B ≥ 0.95 | 세 셀 0.974–1.003, W-A c=32 측정 0건 | ✓ 부분(측정 3/4 cell에서 지지, A가 5쌍 중 4쌍에서 느린 W-A c=8은 경계) |
| H-w2 WAL ≤ 5%(W-A), ≤ 8%(W-B) | A/B ≤ 1.05, 1.08 | 1.021, 1.037, 1.036 | ✓ 지지 |
| H-w3 p95 ≤ 10% | A/B ≤ 1.10 | 0.927, 1.009, 1.024 | ✓ 지지 |
| H-w4 W-A·W-B UPDATE는 두 조건 모두 HOT 아님 | 조건 차이 2%p 이내 | 두 조건 모두 HOT 0%(`n_tup_hot_upd`/`n_tup_upd` = 0) | ✓ 지지 |
| H-w4 W-C(`refund_state`만 갱신) B HOT ≥ 50%, A ≤ 1% | - | W-C 측정 0건(잠금 순번 조정으로 cell 미실행) | ✗ 미측정 |
| H-w5 인덱스 크기: 시작 pending ≤ 400kB, claim ≤ 1MB, run 직후 각 ≤ 20MB | - | 10M 시작(비어 있는 상태) pending 57kB, claim 246kB. run 직후 claim 12.7–43.5MB, pending 6.3–19.6MB | ✓ 시작값, ✗ run 직후(최대 43.5MB) |

- H-w5 run 직후 초과의 원인: VACUUM은 인덱스 page를 회수하지 않아 죽은 항목이 남고(arm A run 사이 12.7–43.5MB), bench 행이 claim-rejected 인덱스에 유입
  - 운영 데이터에는 bench 행이 없고 정기 VACUUM이 죽은 항목을 재사용하므로 기대값은 "비어 있는 상태" 열. 예측 수정 0건, "예측과 다름"으로 기록
- 10M 비어 있는 상태의 인덱스 크기는 EXP-178 3M(32kB, 80kB)의 3.3배 안팎

### 결정

- 판정 규칙 "H-w1 네 셀 모두, H-w2·w3 만족 → V39 유지"에서 W-A c=32 측정 0건이라 조건 전체 충족 불가
  - 얻은 세 셀은 TPS ≥ 0.974, WAL ≤ 1.037, p95 ≤ 1.024로 예측 안. TPS 쌍 방향은 W-A c=8 4/5, W-B 2–3/5로 갈림(부호가 조건이 아니라 시계열 위치와 함께 변함)
- **결정: V39 유지.** 측정된 세 셀 어디에서도 5% 초과 쓰기 비용이 재현되지 않았고, 남은 한 셀(W-A 동시성 32)은 "측정 0건"으로 기록하며 후속으로 남김(재검토 조건: W-A 동시성 32를 같은 프로토콜로 측정할 때, 또는 환불 쓰기 경로나 두 인덱스 정의를 바꿀 때)
- W-C(HOT 손실 상한)도 미측정으로 남김. 코드 읽기 기준 그 손실은 `provider_refund_id`가 불변인 상태 전이(시드 환불의 약 2.2%)에 한정되며, 이 크기를 5% 초과로 주장할 근거 0건

## 시각화

- 도구: pev2 1.25.0(저장소 `explain-visual.sh`의 고정 자산, 로컬 HTML) + Docker Playwright Chromium 1600x720. Grafana 12.1.1 + grafana-image-renderer(저장소 compose와 같은 digest) + Prometheus 2초 scrape + postgres-exporter(커스텀 WAL·대기 질의)
- pev2 캡처 6장은 10M DB의 중앙값 실행(질의별 warm 5회·cold 5표본), Q3 두 장은 pev2 Plan 탭에 buffers 표시를 켜고 plan 영역만 크롭(0,0)–(1120,360) 후 2배 확대한 2240x720 캡처. 이 plan은 Limit → Index Scan 2개 노드뿐이라 캔버스 여백이 큰 것이 plan 모양 자체이고, buffer 수치는 좌측 buffers 범례와 Raw 탭, EXP 표에 기재
- Grafana 6장은 Part 2 W-A 동시성 8 cell의 arm A 실행(04:44:57–04:45:58 KST)과 arm B 실행(04:47:38–04:48:39 KST), 각 60초 run의 절대 epoch 창(05:57–06:01 KST 렌더)
- 각 이미지 아래 한 줄: 무엇을 보면 되는지, run 조건, 결론과의 연결

![q3-lim500-warm-buffers](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1240/q3b-warm-crop.png)

- `q3b-warm-crop.png` — Q3 환불 sweep limit 500, 10M, warm 5회 중앙값(1.95ms), pev2 Raw 탭에서 `Shared Hit Blocks 485`, `Actual Total Time 1.913`을 확인, H-a(485 buffer ≤ 612 상한)의 근거
  - sha256 `1332ef58c935934304a5d6820e81b4040d07115bb44d95e59162c71fb50bbaec`, 1600x720

![q3-lim500-cold-buffers](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1240/q3b-cold-crop.png)

- `q3b-cold-crop.png` — Q3 환불 sweep limit 500, 10M, cold 5표본 중앙값(14.94ms), 같은 탭에서 `Shared Read Blocks 485`, `Shared I/O Read Time`을 확인, H-c(cold p50 15ms < 50ms)와 게스트 cold 한계의 근거
  - sha256 `871e153bd6d84230d4cd3db6de40612c12860a59430356e7d3ccc16a7372f324`, 1600x720

![q2-list100-warm](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1240/q2-list100-warm.png)

- `q2-list100-warm.png` — Q2 claim 보상 대기 목록 limit 100, 10M, warm 5회 중앙값(0.64ms, 849 buffer), Limit → Nested Loop의 `purchase_order_checkout_seller_unique`를 확인, H-a(Q2 849 ≤ 1,500)
  - sha256 `db97b834a54251a4feebd9b18e9aba0b61c90e72ef6fa4eea350e6a4f585cef4`, 1600x720

![q2-list100-cold](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1240/q2-list100-cold.png)

- `q2-list100-cold.png` — Q2 claim 보상 대기 목록, 10M, cold 5표본 중앙값(0.95ms, read 13 + hit 836), 방문 page가 13개뿐임을 확인, H-c
  - sha256 `45041207a69075d2f7d4c464ff26815a67a560866611d777dbe786454cc6b262`, 1600x720

![d-drift-warm](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1240/d-drift-warm.png)

- `d-drift-warm.png` — drift scan 단일 문장, 10M, warm 반복 블록 5회 중앙값(10.86s, 562,547 buffer), Append 아래 세 Hash Join과 hash batch를 확인, H-b1 반증(읽기 3.37배, 시간 6.4배)
  - sha256 `559bcd4637f7b404b5213b321a4e23bd4eecf27cb2af3b191d99e37a1767aaa2`, 1600x720

![d-drift-cold](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1240/d-drift-cold.png)

- `d-drift-cold.png` — drift scan 단일 문장, 10M, cold 5표본 중앙값(14.73s, read 538,532), I/O read 시간이 대부분임을 확인, H-b2 반증(cold/warm 1.36배)
  - sha256 `2e1d00686388891b2f38a0900b023e85b145c8acfaf6c779bffad32910d11b4e`, 1600x720

![wa-c8-arma-tps](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1240/wa-c8-arma-tps.png)

- `wa-c8-arma-tps.png` — W-A 일반 환불, 10M, V39 인덱스 있음, 동시성 8, 60초 run(04:44:57–04:45:58 KST), 커밋/s 3.0–5.5k, arm A TPS 3,912의 시계열 근거
  - sha256 `bff907b719c12d719f07e05fc4507d43491586e679dcc272bd5338562a287816`, 1600x720

![wa-c8-armb-tps](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1240/wa-c8-armb-tps.png)

- `wa-c8-armb-tps.png` — W-A 일반 환불, 동시성 8, V39 인덱스 제거, 60초 run(04:47:38–04:48:39 KST), arm B TPS 3,946, A/B 0.991의 짝
  - sha256 `52c8b57bd53c82da2688c0030a2c7fef8059c6f0ee1ffa0e5a86bd4817d8384a`, 1600x720

![wa-c8-arma-wal](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1240/wa-c8-arma-wal.png)

- `wa-c8-arma-wal.png` — W-A 일반 환불, 동시성 8, arm A, 같은 run의 WAL 생성률, H-w2(WAL 18,821 B/tx)의 근거
  - sha256 `3751742e56ebae8d7a003d4667690cd279c49c75db4e050418c77cb328df30cb`, 1600x720

![wa-c8-armb-wal](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1240/wa-c8-armb-wal.png)

- `wa-c8-armb-wal.png` — W-A 일반 환불, 동시성 8, arm B, 같은 run의 WAL 생성률(18,433 B/tx), A/B 1.021
  - sha256 `a973dc0821ea7d96e1fb8e3a4a271fc2fa4ee0c6e9a103a6d17e72ef48f6a993`, 1600x720

![wa-c8-arma-waits](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1240/wa-c8-arma-waits.png)

- `wa-c8-arma-waits.png` — W-A 일반 환불, 동시성 8, arm A, wait event type별 active backend, Lock/IO 대기가 지배적이지 않음을 확인
  - sha256 `17278ea16bd3d683b16f207a5d1bd095d2bde4626daff23175ab197a7975ac5a`, 1600x720

![wa-c8-armb-waits](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1240/wa-c8-armb-waits.png)

- `wa-c8-armb-waits.png` — W-A 일반 환불, 동시성 8, arm B, wait event type별 active backend, 조건 사이 대기 구성 차이가 작음을 확인
  - sha256 `248f8ec2a8440b6792e3bb0f17f1fd5204920662563aa8366f6f69ba9aa8ee19`, 1600x720

## 한계

- 10M은 이 호스트의 디스크 한도에서 정한 최대 규모이고, 그보다 큰 규모는 외삽(등록한 drift scan 결정 규칙의 근거는 10M 실측)
- "cold"는 VM 게스트 page cache만 비운 상태, macOS 호스트 디스크 이미지 캐시는 대상 밖(`sudo -n true` 실패, `purge`는 암호 필요)
  - 읽기 1회 비용이 실제 NVMe보다 낮음, H-c의 50ms 여유와 H-b의 cold 배수는 이 한계 포함
- 6개 표만 적재(EXP-178 3M은 9개 표). 측정 질의가 읽지 않는 표를 뺐으므로 buffer는 같고 page cache 경쟁과 디스크 총량이 다름
- 합성 데이터(판매자 r³, 구매자 r² 편중). 가장 큰 판매자 값은 상한 시나리오
- Part 2는 5 cell 중 3 cell만 측정(W-A 동시성 8, W-B 동시성 8·32). W-A 동시성 32와 W-C는 lock 잠금 순번 조정으로 미실행
- Part 1 10M warm 첫 블록의 시간 흔들림(60 → 18초)의 원인은 확정 못 함. 반복 블록으로 재현 조건을 남김
- 같은 VM에 다른 에이전트 컨테이너가 상시 있었고(대기 수준, X5 기준으로 판정) VM load1은 Part 2 동시성 32에서 8–13.6

## 검증

- `./gradlew :atlas-application:test --tests com.atlas.payment.PaymentRecoveryIntegrationTest --tests com.atlas.ModuleBoundaryTest`: 20 tests, 실패 0건(`.omp/scripts/fullcheck.sh` 태그 `scale1231`)
- 새 테스트 `driftScanInKeyRangeBatchesFindsTheSameDriftsAsOneBigBatch`는 `findDrifts(int)`가 없는 변경 전 코드에서 컴파일 실패(동작 실패가 아님). batch 경계 비교(batch 1,000 대 2)가 검증 대상
- 문서 검사: `doc-style.py` 통과, `markdownlint-cli2` 0 issues, korean-noun-style `check.py` 오류 0건
- 측정 run 수: Part 1 warm은 3M과 10M 각 12 case × (버림 1 + 5) = 72 실행, cold는 각 8 case × 5표본 = 40(3M 폐기 1), 10M drift 반복 블록 5, A1 5+5, A2 warm 5 pass·cold 5 pass. Part 2는 3 cell × (warm-up 1 + 10 run) = 33 run(폐기 0)
- 원자료(plan JSON, pgbench 로그, TSV)는 저장소 밖 보관(`experiment-artifacts.md`)

## 결론

- 고정 질의 4개는 3.3배 규모에서 buffer 1.0–1.58배로 평평(H-a 지지), cold p50 15ms 이하(H-c 지지). 부분 인덱스와 keyset 성질이 10M에서 유지
- drift scan은 읽는 양이 선형이나 warm 시간은 초선형(H-b1 반증), cold가 warm보다 느리지 않은 회차가 절반(H-b2 반증). 30초 `statement_timeout`까지의 거리가 블록에 따라 5–20초로 줄어 판정 규칙에 따라 키 구간 batch를 적용(ADR-0164)
- V39 부분 인덱스의 쓰기 비용은 측정된 세 cell에서 TPS −2.6%–+0.3%(A/B 0.974–1.003), WAL B/tx +2.1%–3.7%, p95 A/B 0.927–1.024로 사전 등록 상한(5%, 5·8%, 10%) 안. 유지 결정, W-A 동시성 32와 W-C는 측정 0건으로 기록

## 재현

- 하네스: `load-tests/db-scale/` — `load.sh`(순수 함수 시드 적재), `indexes.sh`(적재 중 보조 인덱스 정리), `measure.py`(warm/cold EXPLAIN, 저장소 문장 추출), `drift-batches.py`(A2), `write-cost/write-ab.py`(pgbench A/B), `write-cost/write-report.py`, `observe/`(Prometheus + postgres-exporter + Grafana 패널), `pev2-capture.sh`
- 순서: 컨테이너 기동 → Flyway V1–V40 → `indexes.sh drop` → `load.sh 0 3000000` → `indexes.sh restore` → 시나리오 → `measure.py s3m warm|cold` → 같은 방법으로 10M까지 추가 → `write-cost/write-ab.py setup|run|teardown`
- 컨테이너: `postgres:18.6`, `shared_buffers=1GB`, `work_mem=4MB`, `random_page_cost=1.1`, `track_io_timing=on`, `max_wal_size=1536MB`

## 범위 밖 결정

| 항목 | 이유 | 재검토 조건 |
|---|---|---|
| 앱 레벨 부하(k6)로 환불 처리량 | DB 수준 질문이고 앱 경로는 EXP-179가 불변식으로 검증 | 환불 경로 변경 시 |
| `order_item`, 배송, `admission_ticket` 적재 | 측정 질의가 읽지 않음, 디스크 절약 | 그 표를 읽는 질의를 측정할 때 |
| 10M 초과 규모 | 이 호스트의 디스크 한계 | 디스크 여유 확대 시 |
| 동기 복제·replica | 단일 노드 | 복제 구성 측정 시 |
