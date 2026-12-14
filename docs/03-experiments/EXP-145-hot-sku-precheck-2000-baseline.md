# EXP-145: 핫 SKU 2,000/s 거절 경로 사전 차단 측정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2,000 req/s`, VU `max 3,000`, S/P `P2/S3`

- 상태: ✓ 완료, clean window 네 기준 미달
- 날짜: 2026-12-02
- 관련:
  - [#803](https://github.com/Neo1228/ATLAS/issues/803)
  - [ADR-0122](../02-decisions/adr/ADR-0122-inventory-stock-buckets.md), [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md), [ADR-0054](../02-decisions/adr/ADR-0054-flash-sale-contention-removal.md), [ADR-0042](../02-decisions/adr/ADR-0042-fixed-node-capacity-methodology.md)
  - [EXP-141](EXP-141-hot-sku-bucket-split.md), [EXP-131](EXP-131-hot-sku-order-coordinator-ceiling-baseline.md), [EXP-062](EXP-062-admission-gate-paired-comparison.md), [EXP-063](EXP-063-redis-gate-failopen-and-paired-rerun.md)

**결론: 게이트가 주문측 비용을 100배 줄였지만(5.770 → 0.034 tx/요청) clean window에서도 네 기준 미달. 가장 가까운 redis 조건의 완료는 1,890.5/s(기준의 99.5%). 다음 한계는 재고 행이 아니라 앱(3코어 포화).**

## 문제

- #803의 후보 두 개 중 버킷 행 분산은 이미 구현, 측정, 기각 상태
  - [EXP-141](EXP-141-hot-sku-bucket-split.md): 버킷 8행 조건 970.1/s, 같은 조건 대조군 602.1/s, 네 기준 모두 미달
  - [ADR-0122](../02-decisions/adr/ADR-0122-inventory-stock-buckets.md): 버킷 분할 미채택, 재고 단일 행 경로 유지
  - 이 실험의 버킷 재구현 배제
- ADR-0122가 남긴 다음 레버: 거절 주문 1건의 주문측 총비용
  - 2,000/s offered에서 재고 1,000이면 99%가 거절이고, 거절 1건도 주문 workflow 생성
  - 출처: [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md) 문제 절 "주문당 DB 트랜잭션 약 5.6~5.9개"(원 측정 [EXP-060](EXP-060-hot-sku-admission-gate.md), 재고 100 / offered 1,000/s대 20초)
  - 이번 대조군에서 5.848 tx/요청으로 같은 값을 재확인(재고 1,000 / 2,000/s / 60초)
- 이미 구현된 레버 두 개(옵트인, 기본 비활성)
  - `PrecheckStockAdmissionControl`: workflow 행 생성 전에 위치 판매 가능 수량을 읽고 부족하면 409. 확인된 품절만 `sold-out-ttl`(기본 1초) 동안 프로세스에 기억
  - `RedisStockAdmissionControl`: Redis에서 차감해 admitted/rejected를 결정. 반환 경로를 포함한 보강판
- 위치 서비스 단일 writer 배치를 먼저 하지 않은 이유
  - 두 게이트 모두 거절 99%를 위치 호출 전 종료. 위치 호출은 1,000건뿐이고 배치는 원인 경로 밖
  - ADR-0122 재검토 조건과 같은 순서: 거절 비용을 줄인 뒤 재고 행이 다시 한계인지 측정

## 측정 조건

### 채택 기준 (측정 전 고정, 결과 확인 뒤 변경 0건)

| 지표 | 기준 |
|---|---|
| 완료 | ≥ 1,900/s |
| dropped | ≤ 1% |
| p95 | ≤ 300 ms |
| p99 | ≤ 1 s |
| 재고 보존 | `reserved+claimed=1,000`, `available=0`, 초과 판매 0 |
| 오류 | Hikari timeout 0, `55P03` 0, 예약 타임아웃 0 |

- 하나라도 미달이면 성공 판정 배제

### 방법

- 하네스: `load-tests/run-hot-sku-coordinator.sh`(기존 재사용)
  - 실행: `RATES=2000 DURATION=60s STOCK=1000 GATE=<off|precheck|redis>`
  - 팔: 대조군 `off`, `precheck`, `redis` 각 1회, 같은 세션 연속 실행
- 구매자 5,000의 하네스 대응: k6가 반복마다 고유 주문을 만들고 동시 VU 상한 3,000([EXP-141](EXP-141-hot-sku-bucket-split.md)과 같은 해석)
- 스택: 하네스 compose 그대로
  - 앱 1대(3 CPU/2g), 위치 서비스 1대(1 CPU/1g), 주문 DB(2 CPU/2g), 위치 DB(1 CPU/1g), k6 1대(1 CPU/3g)
  - Redis 팔만 redis 1대(1 CPU/512m) 추가
- 호스트 공변량: 팔마다 `load-before.txt`/`load-after.txt`와 다른 실험 스택 라벨(`other-stacks.txt`). 측정 잠금은 `measure-lock.sh`
- 관측
  - k6 `summary.json`: 완료, dropped, 상태코드, 지연
  - 1초 주기 컨테이너 `docker stats` CPU/메모리, actuator Hikari·process CPU
  - 2초 주기 두 DB의 `pg_stat_activity` wait_event와 `pg_locks` 미허가 대기(`pg-wait.log`)
  - 실행 뒤 같은 조건부 UPDATE의 `EXPLAIN (ANALYZE, BUFFERS)`(별도 행, 트랜잭션 롤백)
  - 실행 전후 `pg_stat_database`/`pg_stat_wal`/테이블 튜플 카운터
  - Redis 팔: `atlas_order_admission_gate_total{result}`(admitted/rejected/fail_open)

## 결과

### clean window (정본)

- 2026-12-02 19:33~19:45, 측정 잠금 아래 단독 실행(PR #959 중복 실행 가드 사용). 실행 전 load1 7.12, 다른 `atlasexp` 라벨 0건
- 팔별 시작/끝 load1(하네스가 `load-before.txt`/`load-after.txt`에 기록)
  - off: 7.12 → 16.44
  - precheck: 16.44 → 12.86
  - redis: 12.86 → 8.01
  - redis 재시도(별도 window): 7.52 → 10.09
- 앞 조건의 종료 값 = 다음 조건의 시작 값(k6 종료와 스택 정리 부하). precheck·redis는 12를 넘는 값에서 시작했으므로 그 절대값은 정본으로 쓰지 않고, 12 미만에서 시작한 off와 redis 재시도, 8.01로 끝난 redis를 함께 기록
- 완료/s = k6 완료 iteration 수 / `testRunSeconds`

| 조건 | 시작/끝 load1 | 완료/s | dropped | p95 ms | p99 ms | tx/요청 | 앱 CPU 평균/최대 | 주문 DB 평균/최대 | 위치 평균/최대 |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| off | 7.12→16.44 | 212.8 | 87.4% | 16,762.7 | 18,668.9 | 5.770 | 160.6/241.7 | 81.0/121.5 | 76.5/99.6 |
| precheck | 16.44→12.86 | 1,563.6 | 21.5% | 1,091.1 | 3,710.0 | 0.041 | 138.1/280.1 | 10.7/40.5 | 18.9/90.9 |
| redis | 12.86→8.01 | 1,890.5 | 5.4% | 408.0 | 1,325.6 | 0.034 | 132.1/268.6 | 8.2/48.3 | 8.1/99.3 |
| redis 재시도 | 7.52→10.09 | 1,697.4 | 14.8% | 658.3 | 2,276.6 | 0.039 | 160.1/281.8 | 12.5/51.8 | 11.5/101.9 |

- 재고 불변식: 네 실행 모두 통과. `available=0`, `reserved=1,000`, `claimed=0`, capacityConserved true, notOversold true
- 오류: precheck·redis 앱 ERROR 0줄, Hikari timeout 0, nonterminal 0. off는 Hikari timeout 34, 앱 ERROR 113줄
- 판정: 네 기준 모두 미달
  - redis: 완료 1,890.5/s(기준 1,900의 99.5%), dropped 5.4%, p95 408.0 ms, p99 1,325.6 ms
  - 같은 조건 두 번(redis)의 완료 차이 193.1/s(10.2%), p95 차이 250.3 ms. 단일 window 판정 분산 큼

### 탐색 window (오염, 참고)

- 실행 2026-12-02 14:37~14:52, 한 작업에서 3팔 연속
  - 시작 load1 6.30, 대조군 직후 14.23, precheck 직후 17.90, 마지막 조건 직후 21.65
  - 다른 실험 스택 라벨 0건
- 오염 근거
  - 같은 조건의 기존 대조군([EXP-141](EXP-141-hot-sku-bucket-split.md), 2026-12-01, load1 3.1~7.9)은 602.1/s인데 이번 대조군은 246.7/s(2.4배 악화)
  - load1이 조건 사이에 3배 넘게 변해 조건 간 순서도 방향 근거 약화
- 값은 원인 귀속 탐색에만 사용

| 조건 | 완료/s | dropped | p95 ms | p99 ms | tx/요청 | 앱 CPU 평균/최대 | 주문 DB 평균/최대 | 위치 평균/최대 | Hikari timeout |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| off | 246.7 | 84.1% | 18,918.1 | 20,219.1 | 5.848 | 173.4/244.3 | 94.9/134.1 | 75.1/113.7 | 25 |
| precheck | 938.2 | 52.1% | 2,389.5 | 6,710.6 | 0.056 | 148.8/276.5 | 16.1/44.8 | 29.5/102.6 | 0 |
| redis | 1,429.9 | 24.7% | 1,583.2 | 3,195.0 | 0.045 | 180.2/298.9 | 15.3/76.0 | 17.1/101.7 | 0 |

- CPU 단위는 컨테이너 한도 대비 %다(앱 300%, 주문 DB 200%, 위치 100%)
- 완료/s = k6 완료 iteration 수 / k6 보고 실행 시간(`testRunSeconds`)
  - 60초 도착 window으로 다시 나눈 환산값 미사용
  - `testRunSeconds`에 VU 생성과 종료 구간 포함
- 이전 판 표의 괄호 값(318.3, 960.2, 1,502.8)은 완료 수를 60초 window으로 나눈 환산값
  - 분자·분모와 적용 이유를 문서에 적지 않았고 네 기준 판정에 쓰지 않아 삭제
- dropped는 `dropped / (완료 + dropped)`. 하네스가 도착률을 못 지킨 건수이고, 서버 지연이 VU를 묶은 결과
- 재고 불변식: 세 조건 모두 통과
  - `available=0`, `reserved=1,000`, `claimed=0`, capacityConserved true, notOversold true
  - 대조군은 응답 시점 201 997건 + 202 3건, 정착 뒤 RESERVED 1,000
- 오류: precheck/redis 조건 앱 ERROR 0줄, Hikari timeout 0, nonterminal 0
  - 대조군은 Hikari timeout 25, 앱 ERROR 84줄
- Redis gate: admitted 1,000, rejected 89,166, fail_open 0

### 재고 행 UPDATE 계획

```text
Update on inventory_location_stock  (actual time=0.213..0.216 rows=0.00 loops=1)
  Buffers: shared hit=10
  ->  Bitmap Heap Scan on inventory_location_stock  (actual time=0.045..0.046 rows=1.00 loops=1)
        Filter: (available_quantity >= 1)
        ->  Bitmap Index Scan on inventory_location_stock_pkey  (actual time=0.017..0.017 rows=1.00 loops=1)
Planning Time: 0.792 ms
Execution Time: 0.366 ms
```

- 실행 조건: 별도 시드 행, 경합 없음, 트랜잭션 롤백. 계획과 버퍼만 인용
- 조건부 UPDATE는 PK 1행 조회 0.366 ms. 행 경합이 남아도 실행 계획이 처리량 한계라는 근거 아님

### 대기 표본

| 조건 | 위치 `Lock/transactionid` 최대 | 위치 미허가 잠금 최대 | 주문 `CPU` 표본 | 주문 `LWLock/WALWrite` 최대 |
|---|---:|---:|---:|---:|
| off | 18 | 19 | 4 | 5 |
| precheck | 18 | 19 | 1 | 0 |
| redis | 16 | 19 | 3 | 0 |

- 표본은 2초 간격 `pg_stat_activity`·`pg_locks` 집계(peak)
- 위치 재고 행 대기는 남지만 위치 DB CPU는 평균 17~30%다. 행 대기가 처리량 한계라는 근거 아님

### 중복 실행 사고와 가드

- 2026-12-02 15:44~16:05 시도는 같은 산출물 디렉터리를 쓰는 하네스 3개가 겹쳐 실행되어 무효
  - 증상: 대조군 44.2/s, Hikari timeout 394, 앱 ERROR 1,517줄, 구간 load1 27, redis 조건 요약 부재
- PR #959가 산출물 디렉터리 원자 잠금, 살아 있는 소유자 확인, 기존 `rate-*/summary.json` OUT 거부를 추가
- 위 clean window = 그 가드 뒤 단독 실행 결과

## 해석

- 거절 비용의 실재
  - 주문측 tx/요청이 5.848 → 0.056(precheck) / 0.045(redis)로 100배 감소
  - 완료는 246.7 → 938.2 → 1,429.9/s로 5.8배 상승
  - 재고 불변식은 세 조건 모두 통과. 거절 비용만 줄이고 초과 판매 0건
- 다음 한계는 앱
  - redis 조건 앱 CPU 최대 298.9%로 3코어 한도에 닿았고, 같은 시각 주문 DB 평균 15.3%, 위치 평균 17.1%다
  - precheck 조건도 앱 최대 276.5%, 주문 DB 16.1%다
  - 두 DB가 유휴에 가까운데 완료가 1,900/s에 못 미친다 → 재고 행·주문 DB가 아니라 앱이 한계
- 버킷과 위치 단일 writer 배치가 이 천장을 바꾸지 못하는 이유
  - 게이트가 거절 99%를 위치 호출 전 종료. 위치 도달은 120,000건 중 1,000건
  - 배치는 그 1,000건의 위치 쓰기를 묶을 뿐이고, 앱의 요청 처리 비용 불변
- 지연의 성격
  - redis p50 112.0 ms, precheck p50 644.3 ms. precheck는 품절 캐시 만료(1초)마다 위치 읽기가 끼고, 첫 재고 소진 구간에 workflow 집중
  - p95/p99 초과는 GC·스레드 대기 후보 잔존. 이번엔 JFR 유효 실행 미확보
- dropped
  - 도착률 2,000/s를 k6 미달 건수. 서버 지연으로 VU가 묶인 결과이고 서버측 증상으로 해석

## 용량 가정

- 프로필: `P2` / `S3`; 실제 조건은 2,000/s / 60초 / stock 1,000, app 3 CPU/2g, 주문 DB 2 CPU, 위치 1 CPU, k6 1 CPU/3g
- 실제 노드: `P2`의 app 4 CPU와 불일치; 2,000/s / stock 1,000 / 5초 polling 부하 조건만 일치, 앱 코어는 3으로 축소
- 실측 clean window: off 212.8/s, precheck 1,563.6/s, redis 1,890.5/s(재시도 1,697.4/s); 네 기준(≥1,900/s, dropped ≤1%, p95 ≤300 ms, p99 ≤1 s) 전부 미달
- 산정: 거절 1건당 주문측 tx 5.848→0.041(precheck)/0.034(redis), 완료 212.8→1,890.5/s; 앱 CPU 최대 281.8%로 3코어 포화, 주문 DB 평균 8.2–12.5%
- 신뢰도: 측정(조건당 n=1); 누락 가정: 반복 / 신뢰구간, load1 12 이상에서 시작한 조건의 절대값
- 상세: [capacity-claim-register#exp-145](../02-decisions/capacity-claim-register.md#5-문서별-등록)

## 한계

- 조건당 n=1, 신뢰구간 미산출. 값은 탐색값이고 clean window 정본 미확보
- 조건 사이 load1이 6.30 → 21.65 변동, 같은 조건 기존 대조군 대비 2.4배 악화. 절대값으로 "2,000/s 불가" 확정 배제
- JFR 60초: 실행한 두 번 모두 유효 window 미확보
  - 한 번은 fail_open 1,750건으로 붕괴(211.2/s 수준), 한 번은 중복 실행 사고 구간
  - 그 붕괴 실행의 young GC 정지 87~411 ms 관측은 가설일 뿐 판정 근거 아님
- 1,000개 무작위 SKU의 `/availability`·`findStock` 동일성: 하네스가 SKU 1개만 시드하므로 검증 대상 아님. 대신 k6 INVARIANT가 API 응답의 보존식을, report가 workflow RESERVED와의 일치를 검사
- precheck 게이트는 자체 카운터를 내지 않아 거절 건수는 409 수와 tx/요청으로만 확인
- [EXP-062](EXP-062-admission-gate-paired-comparison.md)와 조건 차이
  - 이번: 60초 지속, 2,000/s, 재고 1,000, 위치 1 CPU
  - EXP-062: 워밍업 10초 + 측정 30초, 재고 100, 위치 2 CPU
- 수평 확장(앱 2~3대) 칸: 운영 토폴로지가 3대가 아니므로([ADR-0042](../02-decisions/adr/ADR-0042-fixed-node-capacity-methodology.md) "3 replica는 비교용 실험, 서비스 목표 아님") 별도 표 미구성

## 판단

- #803 조건에서 clean window 네 실행 모두 네 기준 미달. 게이트의 기본 적용 근거 없음, 옵트인 유지
- 원인 귀속 유지: 재고 행이 아니라 앱 CPU. redis 조건 앱 CPU 최대 268.6~281.8%인 같은 시각 주문 DB 평균 8.2~12.5%, 위치 평균 8.1~11.5%
- 후속 후보
  - (가) 앱 인스턴스 증설에서 같은 2,000/s 측정: "단일 앱 한계"와 "수평 확장 후 한계" 분리
  - (나) 게이트 경로 CPU 프로파일(JFR/async-profiler)로 요청당 비용 귀속: 게이트 조회, JSON, 예외, 서블릿 중 어디인지
  - (다) 요청당 비용 감소: 40스레드·accept 100 설정이 DB 10커넥션 전제라 게이트 경로(DB 미사용)에 맞는지 검토
- redis는 완료 기준의 99.5% 도달, dropped 5.4%, p95 408ms, p99 1,326ms는 미달. 다음 레버 = 앱 요청당 비용과 지연(GC/스레드)
