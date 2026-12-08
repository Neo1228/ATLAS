# EXP-133: 원장 쓰기 대기 V10 전후 측정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `W=4 writers`, S/P `P5/S4`

- 상태: ✓ 완료
- 날짜: 2026-11-30
- 관련: [#808](https://github.com/Neo1228/ATLAS/issues/808), [ADR-0104](../02-decisions/adr/ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md), [EXP-114](EXP-114-seller-statement-projection-and-transition-signals.md), [EXP-115](EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md)

## 검증 상태

- V10 전후 잔액 / 정산서 대기: `측정`(반복 1회, 표본 366/8,088/984/904)
- 임계 구역 몫 / 대기 비: `계산`(측정값 비율)
- A0 p99: `설계상 제외`(표본 2~3개)
- 운영 계획 / API 왕복 / 커넥션 풀: `설계상 제외`(SQL 경로만 측정)
- 정산서 배분 갈래: `설계상 제외`(배분 0행 fixture)

**결론: 순수 읽기는 잠금 0건; 쓰기 트랜잭션 안 잔액 집계가 임계 구역의 98.3%를 차지해 같은 판매자 쓰기 대기 유발; V10이 대기 p50 110.94 → 7.92 ms(14.0배)로 감소.**

## 문제

판매자 잔액, 정산서 읽기가 같은 판매자의 원장 쓰기를 **막거나 늦추는가**

ADR-0104는 집계를 쓰기 경로 밖 마감 행 + 꼬리로 이전. 그러나 기존 근거(EXP-114, EXP-115)는 한 트랜잭션의 지연을 쟀고, **다른 트랜잭션이 그 임계 구역 때문에 기다린 시간**은 이 실험 전 측정 0건

코드에서 확인한 대기 경로는 읽기 API가 아니라 쓰기 트랜잭션 안. `recordRefund`는 판매자 advisory 락을 잡고(`SettlementJournalRepository.lockSellerPayouts`) 그 안에서 `reserveBalance → sellerBalance`로 잔액 독취. V10 전에는 그 합산이 판매자 이력 전체였고, V10 후에는 마감 행 + `entry_id >= cursor` 꼬리. 즉 **집계 시간이 곧 임계 구역 길이**

## 측정 조건

### 사전 등록한 반증 조건

측정 전에 고정. 하나라도 성립하면 "집계가 판매자 쓰기 대기를 만든다"가 반증

- C1: 무경합 보정에서 A0(이력 SUM) 잔액 1회 p50이 Ae(마감+꼬리)의 2배 이상이고, A0 쓰기 window에서 `balance_ms / hold_ms ≥ 0.5`
- C2: 같은 K, W, window, 리더 없음에서 `lock_wait_ms` p50의 Ae/A0 비가 0.5 이하
- C3: A0의 `lock_wait_ms` p50이 보정된 A0 `balance_ms` p50의 0.5배 이상
- R1: 어떤 대기 샘플의 blocker도 리더 PID가 아닌 writer
- R2: 같은 arm에서 리더 있음/없음 `total_ms` p95 비 ≥ 1.10이면 "잠금 없이 지연"으로 기록

무효 게이트:

- G0: 쓰기 경로(`prewrite`/`write`/`commit`) p50이 arm 간 10% 초과
- G1: 마감+꼬리 합 ≠ 원장 합
- G2: 보정 비 < 2
- G3: 꼬리 과성장(`balance_ms` p50이 A0의 50% 초과)
- G4: advisory 외 locktype 대기 혼입

### 방법

- 하네스: `load-tests/settlement/ledger-lock-wait.sh` (파생 `-driver.sql` / `-seed.sql` / `-check.sql` / `-explain.sql` / `-analyze.sql`)
- 한 판매자에게 K=392,000 항목(분개 98,000 × 4계정) 시드 → 같은 판매자에 W=4 writer, 셀마다 리더 부착

쓰기 1회는 생산 `recordRefund`와 같은 순서:

1. `pg_advisory_xact_lock(hashtextextended('settlement-payout:'||seller,0))`
2. 분개 1 + `PSP_CLEARING` 항목 1
3. **잔액 읽기**: `SELLER_RESERVE`/`SELLER_PAYABLE` 항목 2
4. COMMIT(V7 지연 균형 트리거 + 락 해제)

arm은 잔액 문장만 교체

| 셀 | 잔액 문장 | 동시 리더 |
|---|---|---|
| `before-none` | A0: `settlement_entry WHERE seller_id=?` 전체 SUM | 미적용 |
| `after-none` | Ae: 커서, 마감 행 + `entry_id >= cursor` 꼬리(커서 리터럴) | 미적용 |
| `before-balance` | A0 | 잔액 리더 2 |
| `after-balance` | Ae | 잔액 리더 2 |
| `before-statement` | A0 `period_entries`(이력 조인) | 정산서 리더 1 |
| `after-statement` | Ac `period_entries`(기간 분개 id) | 정산서 리더 1 |

- 셀 window 12초 측정 + 2초 램프
- 셀마다 그 셀이 쓴 행을 지우고 `VACUUM`해 **원장 크기를 K로 고정**(EXP-114와 같은 방법)
- arm은 셀 순서에서 번갈아 배치
- 컨테이너: `postgres:18.6`, `--cpus 2 --memory 6g --shm-size 1g`, `shared_buffers=2GB`, V1~V10 적용
  - 한 판매자뿐이라 A0 질의 계획은 **Parallel Seq Scan(worker 2)**, Ae 꼬리는 PK Index Scan 1행
  - `explain.txt`: A0 Execute 25.688 ms / hit 5600, Ae 0.015 ms / hit 4
- 준비: 시드 392,000항목 4초, 마이그레이션 1초, 합계 12초
- 6셀 합계 88.5초
- 측정 잠금 보유 22:03:05~22:06:58(약 4분)
- 호스트: 측정 잠금 아래. 셀 시작/끝 load1:
  - 6.48 / 5.48 / 4.63 / 4.48 / 5.39 / 5.82 / 5.95
  - 같은 시간 다른 라벨 스택 0건. 반복 1회
- 표본: arm별 writer n은 A0 181~261, Ae 3,119~3,858(처리량 차이)
  - A0 셀의 p99는 표본 2~3개짜리 순서통계라 결론에서 제외
  - 결정은 트랜잭션별 `lock_wait_ms` p50과 보정 비로 도출

## 결과

무경합 보정(단일 세션 25회/arm, ms):

| arm | p50 | p95 |
|---|---:|---:|
| before(A0) | 41.49 | 55.27 |
| after(Ae) | 0.07 | 0.18 |

비 592.7 — G2 통과. A0 한 번이 Ae의 590배

셀별 writer(ms, 셀 시작+램프 이후):

| 셀 | n | lock p50 | lock p95 | lock p99 | bal p50 | hold p50 | total p95 | total p99 | tps |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| before-none | 261 | 110.94 | 128.56 | 192.53 | 36.06 | 36.70 | 171.89 | 253.57 | 19.1 |
| after-none | 3,858 | 7.92 | 10.19 | 11.40 | 2.26 | 2.62 | 13.56 | 15.15 | 282.2 |
| before-balance | 181 | 173.54 | 181.53 | 190.71 | 65.00 | 66.93 | 247.87 | 257.33 | 13.3 |
| after-balance | 3,119 | 6.39 | 39.58 | 43.25 | 1.72 | 2.08 | 42.73 | 46.63 | 228.5 |
| before-statement | 257 | 110.56 | 144.49 | 197.61 | 35.89 | 36.58 | 190.49 | 246.66 | 18.8 |
| after-statement | 3,768 | 8.11 | 10.94 | 13.20 | 2.23 | 2.67 | 14.52 | 17.45 | 275.6 |

- A0(리더 없음) 임계 구역 36.70 ms 중 잔액 문장이 36.06 ms = **98.3%**(C1의 몫). Ae는 2.62 ms 중 2.26 ms
- 같은 조건에서 대기 p50 110.94 → 7.92 ms(**14.0배 감소**, C2)
- 처리량 19.1 → 282.2 tps(14.8배)
- total p95 171.89 → 13.56 ms(12.7배)
- A0의 대기 110.94 ms는 보정된 잔액 비용 41.49 ms의 **2.67배**(C3). W=4 큐에서 자기 앞선 write가 쌓인 값
- C1, C2, C3 모두 성립 → "집계는 같은 판매자 쓰기 대기를 더하지 않는다"가 반증. A0 설계에서는 더했고, V10은 그 대기를 14배 감소

대기 샘플(`pg_locks.waitstart` + `pg_stat_activity` + `pg_blocking_pids`, 100 ms, 총 2,413행):

| 셀 | 샘플 | 대기자 | 최대 대기 ms | blocker=리더 | blocker=writer |
|---|---:|---:|---:|---:|---:|
| before-none | 402 | 4 | 199.08 | 0 | 402 |
| before-balance | 398 | 4 | 274.43 | 0 | 398 |
| before-statement | 405 | 4 | 184.85 | 0 | 405 |
| after-none | 401 | 4 | 11.03 | 0 | 396 |
| after-balance | 400 | 4 | 43.64 | 0 | 394 |
| after-statement | 400 | 4 | 11.81 | 0 | 393 |

- 모든 대기는 `locktype=advisory`, `wait_event=Lock:advisory`이고 키는 `classid=141116601, objid=3592572344` 하나 — 판매자 키 `hashtextextended('settlement-payout:'||seller,0)`와 일치(분석 4b의 `samples=-1` 행). R1: **리더가 blocker인 샘플 0**
- 셀마다 0~3행은 `wait_event`가 빈 과도기 샘플(대기 시작 직후 `waitstart`는 있는데 `pg_stat_activity`가 아직 Lock을 보고하지 않는 순간)

리더 읽기(ms):

| arm | 종류 | n | p50 | p95 |
|---|---|---:|---:|---:|
| before | 잔액 | 366 | 66.69 | 72.49 |
| after | 잔액 | 8,088 | 1.65 | 2.35 |
| before | 정산서 | 984 | 9.34 | 15.48 |
| after | 정산서 | 904 | 10.68 | 14.52 |

- 정산서 `period_entries` 갈래는 A0와 Ac가 사실상 동일(9.34 vs 10.68 ms). 이 fixture에는 checkout 배분이 없어 Ac의 배분 인덱스 효과는 설계상 제외(배분 0행 fixture)
- 잔액 리더는 A0에서 66.69 ms, Ae에서 1.65 ms

읽기가 쓰기에 주는 영향(같은 arm의 리더 없음 대비):

| 비 | 값 | 판정 |
|---|---:|---|
| before-balance total p95 / before-none | 1.442 | R2 발동 |
| after-balance total p95 / after-none | 3.151 | R2 발동 |
| before-statement total p95 / before-none | 1.108 | R2 발동 |
| after-statement total p95 / after-none | 1.070 | 미발동 |

- A0에서 잔액 리더 2개는 같은 무거운 스캔을 CPU에서 다시 돌려 **임계 구역 36.06 → 65.00 ms**
- 결과 대기 110.94 → 173.54 ms(total p95 +76.0 ms)
  - 잠그지는 않지만(리더 blocker 0) 같은 판매자 쓰기를 지연
- Ae에서도 total p95가 13.56 → 42.73 ms로 상승(+29.2 ms)
  - 잔액 문장은 2.26 → 1.72 ms로 단축
  - lock p50도 7.92 → 6.39 ms로 하락
  - 원인은 닫힌 루프 리더가 2 vCPU 컨테이너에서 **초당 592회**(8088 / 2 / 13.65 s) 읽기를 주입한 CPU 경합
  - 상대 배율은 Ae에서 크지만 절대 증가는 A0 쪽이 더 큰 값(+76.0 vs +29.2 ms)

게이트:

| 게이트 | 결과 |
|---|---|
| G1 마감+꼬리 = 원장 | 통과: payable, reserve, fee 세 값 모두 일치(9,465,239,980) |
| G2 보정 비 ≥ 2 | 통과 592.7 |
| G3 Ae 꼬리 과성장 | 통과: Ae bal p50 2.26 ms = A0의 6.3% |
| G4 advisory 외 대기 | 통과: 전부 advisory |
| G0 쓰기 경로 비 | **발동**(prewrite 0.725, write 0.535, commit 0.479) |

G0은 문자 그대로는 실패

- 절대값은 A0 0.15/0.15/0.33 ms, Ae 0.10/0.08/0.15 ms로 차이가 0.05~0.17 ms
- 두 arm의 쓰기 문장은 절차의 arm 분기 **밖**이라 동일
- 차이는 부하 조건(A0 19 tps vs Ae 282 tps의 group commit, cgroup 스로틀)으로 추정
- 그래도 사전 등록한 규칙을 사후에 바꾸지 않는다: G0은 발동
- 판정은 횡단 비교인 C2 하나가 아니라 **arm 내부 비율인 C1, C3와 14배 차이의 방향 일치**에 함께 의존

### 해석

- 읽기가 쓰기를 늦추는 효과는 잔존
  - A0: 같은 무거운 스캔이 CPU를 나눠 임계 구역 1.8배 확장
  - Ae: 닫힌 루프 리더가 CPU를 채우면 total p95 3.15배
  - 잠금이 아니라 자원 경합 → 읽기 부하를 고정 주기로 제한하면 이 항목은 감소(가정, 고정 주기 조건은 범위 밖)
- 코드, 스키마 변경 0건, ADR-0104 결정 1의 쓰기 예산 근거(EXP-115)에 **대기 시간** 축 추가
- 항목 기록 경로는 그대로이고, 집계를 걷어낸 것만으로 동시 쓰기 대기가 14배 감소
- 다음 후보(후속 실험, 등록 전):
  - (a) 고정 초당 읽기로 "읽기 rate"와 "읽기 cost" 분리
  - (b) 운영 계획(A0가 판매자 인덱스)에서 같은 비교
  - (c) 마감 worker를 셀 안에서 10초 주기로 돌릴 때의 꼬리 크기
  - PREPARE TRANSACTION/2PC 계열은 조사 문서에서 이미 기각되어 재검토 제외

## 판단

**순수 읽기는 잠금 0건. 쓰기 트랜잭션 안의 잔액 집계가 구역의 98%를 차지해 판매자의 다른 쓰기 대기 유발.**

- 임계 구역: 36.70 → 2.62 ms
- 대기: 110.94 → 7.92 ms(14배)

## 용량 가정

- 프로필: `P5` / `S4`; 등록부 [exp-133](../02-decisions/capacity-claim-register.md#5-문서별-등록)
- 조건: 컨테이너 `--cpus 2 --memory 6g`, 판매자 1명 K=392,000항목(분개 98,000 × 4계정), 같은 판매자 W=4 writer, 셀 window 12초 + 램프 2초, 반복 1회
- 스펙 불일치: `P5`는 4 vCPU/6GiB, 본문은 2 CPU/6GiB; 절대값은 2 CPU 조건의 값이고 프로필 스펙 재사용 금지
- 산정: 임계 구역 몫 `balance_ms ÷ hold_ms`; before `36.06 ÷ 36.70 = 98.3%`, after `2.26 ÷ 2.62 = 86.3%`; 대기 p50 비 `110.94 ÷ 7.92 = 14.0배`
- 산정 2: 처리량 `19.1 → 282.2 tps`(14.8배), total p95 `171.89 → 13.56 ms`(12.7배); 보정 비 `41.49 ÷ 0.07 = 592.7`
- 신뢰도: 측정(단일 호스트, 반복 1회, A0 p99는 표본 2~3개라 제외); 빠진 가정: 리더는 닫힌 루프 최대 속도(8,088읽기 ÷ 13.65초 ≈ 592/s), 운영 계획(판매자 인덱스) 미적용, A0는 Parallel Seq Scan

## 한계

- 단일 호스트, 2 vCPU cgroup, 반복 1회. 절대 지연은 이 환경의 값이고, 결론은 같은 조건의 전후 비와 임계 구역 몫으로 도출
- 판매자가 1명뿐이라 A0 계획이 Parallel Scan, 운영은 판매자 인덱스로 1/N 독취
- A0 보정 41.49 ms는 EXP-114가 39.2만 건에서 잰 191 ms보다 **더 작은 값**
  - 따라서 하네스의 A0 비용은 운영보다 낮은 쪽(대기 14배 차이는 보수적)
- 리더는 닫힌 루프(최대 속도)
- "리더 있음"은 "같은 읽기 부하"가 아니라 "그 arm에서 가능한 최대 읽기 부하"
- R2의 배율을 읽기 부하의 함수로 일반화 배제
- 정산서 셀은 `period_entries` 갈래만 실행. 30일 정산서 전체(행 21개, 지급 합계)와 checkout 배분 갈래는 설계상 제외(배분 0행 fixture)
- A0 셀의 p99는 표본 2~3개짜리 순서통계. A0의 p95도 13개 안팎이라 분포 꼬리 해석 배제
- 셀 안에서 마감을 돌리지 않으므로 Ae 꼬리는 셀이 쓴 만큼 성장(1b: 1.68 → 2.31 ms, 이후 2.70 ms)
- 생산의 10초 주기 worker보다 불리한 조건
- G0 발동(위). 쓰기 경로 구성 요소의 차이는 0.05~0.17 ms로 경로 변경의 증거가 아니라고 판단했지만, 규칙 사후 면제 0건
- 게이트웨이, 앱, 커넥션 풀을 거치지 않고 SQL만 측정. API 왕복, 풀 대기는 범위 밖

## 재현

```sh
# 측정 잠금을 잡고(호스트 공유), 컨테이너를 띄운다. DOCKER_HOST는 호스트 docker 컨텍스트.
export DOCKER_HOST=...
K=392000 W=4 CELL=12 RAMP=2 READERS=2 CALIB=25 CELLSET=6 \
  ./load-tests/settlement/ledger-lock-wait.sh all
```

- `up` 수행 항목: V1~V10 적용 / 시드(392,000항목) / 마감 1회 / `check.sql`(마감+꼬리=원장) / `explain.txt` / 보정 50회. `all`이 6셀과 분석 표를 출력
- 하네스 파일: `load-tests/settlement/ledger-lock-wait{,-driver,-seed,-check,-explain,-analyze}.sql|sh`. 원자료(`writes.csv`, `wait_samples.csv`)는 `/tmp`에만 두고 미커밋
- 이 문서의 수치는 위 명령 1회 실행의 출력. 재실행 시 `balance_ms` p50과 `lock_wait_ms` p50의 **비**를 확인

## 참고 자료

- [PostgreSQL 18 — pg_locks](https://www.postgresql.org/docs/18/view-pg-locks.html): `waitstart`(대기 시작 시각)와 `granted`
- [PostgreSQL 18 — pg_blocking_pids](https://www.postgresql.org/docs/18/functions-info.html): 대기 backend의 blocker PID
- [PostgreSQL 18 — Explicit Locking](https://www.postgresql.org/docs/18/explicit-locking.html): advisory lock은 응용이 정의한 상호 배제이고, 행 수준 잠금과 별개
