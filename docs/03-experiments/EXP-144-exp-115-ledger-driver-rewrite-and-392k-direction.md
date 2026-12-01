# EXP-144: EXP-115가 지운 원장 구동기를 다시 써서 판매자 항목 392,000건에서 환불 분개 방향을 재현한다

- 상태: ✓ 완료(PostgreSQL 18.6, 단일 호스트, 합성 원장 항목 4,392,000행). 판매자 항목 392,000건에서 환불 분개 트랜잭션의 p50이 before 73~80 ms에서 after 0.60 ms로 줄었고(W=1, 2회), 잔액 문장이 읽는 버퍼도 62,277에서 28로 줄었다. 방향은 EXP-115와 같다. 9.7M 데이터셋과 `937.6 → 1.3 ms`는 다시 재지 않았다.
- 날짜: 2026-12-01
- 관련: [#839](https://github.com/Neo1228/ATLAS/issues/839), [EXP-115](EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md), [EXP-114](EXP-114-seller-statement-projection-and-transition-signals.md), [ADR-0104](../02-decisions/adr/ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md), [재현성 현황](reproducibility-status.md)

## 문제 한 문장

EXP-115의 성능 구동기(`run_cell.sh`, `check_e.sql`, `gen_ledger.sql`)는 커밋되지 않았고 git 이력에도 없어, ADR-0104의 핵심 주장 "판매자 락 안 환불 분개의 보류 잔액 읽기가 판매자 이력과 무관해졌다"(9.7M행, 937.6 → 1.3 ms)를 clone 직후 재측정할 수 없다([재현성 현황](reproducibility-status.md) C등급, 격차 1순위). 구동기를 최소로 다시 쓰고 판매자 항목 392,000건 한 점에서 before(이력 전체 합산)/after(마감 + 꼬리) 방향이 재현되는지 잰다.

## 재현하는 것과 재지 않는 것

| 구분 | 내용 |
|---|---|
| 재현 | 판매자 항목 392,000건(98,000 capture 분개 × 4계정)에서 환불 분개 트랜잭션(락 + 보류 잔액 + 분개 1 + 항목 3)의 p50·p95와 잔액 문장의 버퍼 수. before/after × W=1·W=4 |
| 재지 않음 | EXP-115의 9,704,275행 데이터셋과 그 `937.6 → 1.3 ms`, 정산서(S100k·S1m), capture·checkout 쓰기 칸, 성장 표 sweep. 9.7M 재적재·측정은 이 창(약 45분)을 넘고, 방향 확인에는 392k 한 점이면 충분하다 |

## 구동기

`load-tests/settlement/ledger-driver/`에 커밋했다. 파일별 역할은 그 디렉터리의 `README.md`에 있다. 요점:

- **데이터가 결정적이다.** 난수를 쓰지 않는다. `recorded_at`은 고정 앵커 `2026-11-30T00:00:00Z`에서 730일 안에 결정적으로 흩어지고, `journal_id`는 `md5(seq)`, `entry_id`는 앵커 시각 48비트 + 행 번호다. 같은 변수로 두 번 시드하면 행 수·id·커서가 같다.
- **before 문장**은 `SettlementJournalRepository.sellerBalance`(V10 이전)를, **after 문장**은 V10 이후 `sellerBalance`(마감 행 + 커서 이후 꼬리, 커서는 리터럴)를 그대로 옮겼다. 트랜잭션 앞에는 `pg_advisory_xact_lock(hashtextextended('settlement-payout:' || seller, 0))`가 있다.
- **배경 원장**은 대상 판매자가 표의 약 9%가 되게 넣는다(판매자 5,000명 × capture 분개 200건). 대상 판매자만 있으면 계획기가 순차 스캔을 고르고 힙이 시간순으로 붙어 있어 EXP-114 데이터와 모양이 달라진다.
- **시드 검사 3종**(`verify.sql`): 분개별 차대 불균형 0, 항목 없는 분개 0, 마감 + 꼬리 = 전체 이력(판매자·계정별) 0.

## 실행한 명령

```bash
export DOCKER_HOST=unix://$HOME/.colima/default/docker.sock
D=load-tests/settlement/ledger-driver
OUT=~/atlas-ledger-driver ./$D/run.sh up
OUT=~/atlas-ledger-driver ./$D/run.sh explain
OUT=~/atlas-ledger-driver ./$D/run.sh cells
./$D/run.sh down
```

측정은 호스트 잠금(`.omp/scripts/measure-lock.sh acquire ledgerdriver 45`)을 쥔 구간에서만 돌렸다. 컨테이너는
`postgres:18.6`, `--cpus 4 --memory 6g --shm-size 1g`, `shared_buffers=2GB`, `max_wal_size=8GB`,
`checkpoint_timeout=30min`, `track_io_timing=on` 하나다. 셀마다 load1(전/후)과 다른 라벨 컨테이너를 기록했다. 실행한 스크립트는 커밋한 파일과 바이트가 같다(같은 파일을 복사해 `SQL_DIR`만 지정했다).

## 데이터와 조건

- 호스트: Apple M3 Pro(Mac15,6), 11 CPU, 18 GiB. Colima VM 8 vCPU·12 GiB. 컨테이너 `--cpus 4 --memory 6g --shm-size 1g`.
- 이미지/설정: `postgres:18.6`, `shared_buffers=2GB`, `max_wal_size=8GB`, `checkpoint_timeout=30min`, `track_io_timing=on`. 컨테이너는 하나만 띄웠고, 시작 시 다른 `atlasexp` 컨테이너 0, 셀마다 다른 라벨 컨테이너 `none`이었다.
- 기준 커밋: `134d625c`. 스크립트 기본값 `JOURNALS=98000 BG_SELLERS=5000 BG_JOURNALS=200 BT=60 BW=30 AT=150 AW=80`.
- 적재: 분개 1,098,000(대상 98,000 + 배경 5,000×200), 항목 4,392,000(대상 392,000, 표의 8.9%), 꼬리 1,200행(그중 대상 116행). 시드·마감 25초(10:33:50~10:34:15), 인덱스·`VACUUM ANALYZE`·검사 16초.
- 크기: 항목 표 490 MB, 항목 인덱스 447 MB, 분개 표 156 MB, DB 1,134 MB(1,188,820,671 바이트).
- 시드 검사: 분개별 차대 불균형 0, 항목 없는 분개 0, 마감 + 꼬리 = 전체 이력 0(3계정). `reset.sql` 뒤에도 셀이 넣은 환불 항목이 커서 아래로 들어간 경우 0(칸마다 확인).
- 손계산 대조: 시드 분개만 골라 계정별로 더한 값(각 98,000행)이 생성식으로 계산한 값과 같았다. PSP_CLEARING 차변 10,288,201,000, PLATFORM_FEE 대변 308,597,520, SELLER_RESERVE 대변 514,363,500, SELLER_PAYABLE 대변 9,465,239,980.
- load1: 7.32(시작) → 8.84(`VACUUM ANALYZE` 직후) → 셀 6.55~8.84. 첫 회차의 before 칸 두 개는 8.84·8.78이었고(자체 기준 8 초과), 두 번째 회차는 7.69·7.56·6.78·6.55였다. 버퍼 수는 부하와 무관한 값이라 방향 판정에는 두 회차를 같이 쓴다.

## 결과

잔액 문장의 버퍼(`EXPLAIN (ANALYZE, BUFFERS)`, 캐시 데운 상태, 1회):

| arm | 계획 | 버퍼 | 실행 |
|---|---|---|---|
| before | `Parallel Bitmap Heap Scan`(worker 2) + `Bitmap Index Scan on settlement_entry_seller_account_side_idx`(인덱스 행 392,000) | 62,277(힙 블록 61,888) | 212.079 ms |
| after | 마감 행·커서 조인 + `Index Scan using settlement_entry_pkey`(`entry_id >= 커서`, 1,200행 중 대상 116행) | 28(꼬리만 26) | 0.232 ms(꼬리 문장 0.153 ms) |

환불 분개 트랜잭션(`pgbench`, 문장은 `SettlementJournalRepository` 그대로, 1회당 트랜잭션 수 `n`):

| 회차 | arm | W | n | tps | p50 ms | p95 ms |
|---|---:|---:|---:|---:|---:|---:|
| 1 | before | 1 | 60 | 9.51 | 80.346 | 196.729 |
| 1 | before | 4 | 120 | 10.96 | 306.679 | 607.727 |
| 1 | after | 1 | 150 | 1,118.03 | 0.628 | 2.643 |
| 1 | after | 4 | 320 | 1,406.07 | 2.583 | 4.057 |
| 2 | before | 1 | 60 | 12.73 | 73.186 | 115.941 |
| 2 | before | 4 | 120 | 12.98 | 288.407 | 355.711 |
| 2 | after | 1 | 150 | 1,471.34 | 0.595 | 0.933 |
| 2 | after | 4 | 320 | 1,338.23 | 2.569 | 4.834 |

W는 같은 판매자를 동시에 환불하는 클라이언트 수다. 락이 트랜잭션을 직렬화하므로 W=4의 p50은 대기열을 포함한다. 두 회차 모두 after의 셀 뒤 꼬리는 1,650행(W=1)·2,160행(W=4)까지 자랐고(트랜잭션당 3행), `reset.sql`이 다음 칸 앞에서 되돌렸다.

## 해석

- **방향이 재현됐다.** 잔액 읽기는 before에서 62,277버퍼(392,000 인덱스 행, 61,888 힙 블록)를, after에서 28버퍼(꼬리 1,200행 중 대상 116행)를 읽었다. 버퍼 비 2,224배, 트랜잭션 p50 비는 W=1에서 123~128배(73~80 → 0.60 ms), W=4에서 112~119배(288~307 → 2.57~2.58 ms)다.
- **W=4는 두 arm 모두 대기열을 잰다.** before W=4 p50(288~307 ms)은 W=1의 약 4배로, 4개 클라이언트가 advisory 락 뒤에서 기다린 값이다. after도 W=1의 약 4배(2.57 ms)다. 처리량은 before 9.5~13.0 tps, after 1,118~1,471 tps로 100배 이상 벌어진다.
- **EXP-115와 같은 자리의 값이다.** EXP-115 R100k(A0, 9.7M행 표)는 p50 368.231 ms, 버퍼 71,888이었고, 이 실험의 392k 판매자는 p50 73~80 ms, 버퍼 62,277이다. 버퍼는 같은 자릿수다. 절대 시간이 작은 것은 표가 4.39M행(9.7M의 45%)이고, EXPLAIN의 실행 시간(212 ms)과 pgbench p50(73~80 ms)이 보여주듯 계획·동시 실행에 따라 같은 문장의 시간이 3배 안에서 흔들리기 때문이다. after는 EXP-115의 채택안(Ae, 0.66~1.3 ms)과 같은 자리(0.60 ms)다.
- **계획이 말하는 것.** before는 판매자 인덱스로 392,000행을 찾은 뒤 힙 블록 61,888개를 읽는다. after는 `entry_id` 기본 키로 꼬리 1,200행만 훑고, 그중 판매자 조건에 맞는 116행만 더한다. 읽는 양이 판매자 이력이 아니라 꼬리 크기에 붙어 있다는 것이 이 실험의 핵심 증거다.

## 한계

- **절대값은 C급이다.** 단일 호스트, 컨테이너 1대, 셀 2회 반복이다. 판정에 쓴 것은 버퍼·행 수(A급 카운트)와 두 회차에서 방향이 같은 p50 비다.
- **9.7M을 재지 않았다.** 이 표는 항목 4,392,000행이고, EXP-115의 9,704,275행·`937.6 → 1.3 ms`는 원 구동기가 없어 여전히 재측정 대상이다. 같은 구동기의 `JOURNALS`·`BG_*`를 키우면 9.7M을 만들 수 있지만 배경 mix(배분·checkout·payout)가 달라 그대로 같은 데이터는 아니다.
- **배경 원장이 단순하다.** 배경 분개는 모두 capture 모양이고 배분 표가 없다. before의 계획(판매자 인덱스 비트맵)은 이 구성에서 나온 것이며, checkout 배분 갈래가 섞이면 정산서 쪽 계획은 달라진다(이 실험은 환불 분개 한 칸만 본다).
- **환불 항목이 3개 고정이다.** 실제 코드는 읽은 보류 잔액만큼 보류에서 먼저 차감해 이 데이터에서는 항목이 2개가 된다. before/after가 같은 항목 문장을 쓰므로 잔액 읽기 비교에는 영향이 없지만, 트랜잭션 절대 시간에는 1행 차이가 있다.
- **꼬리가 칸 안에서 자란다.** 마감 worker를 칸 안에서 돌리지 않아 after의 꼬리가 W=1 450행, W=4 960행 늘었다. 그래서 첫 회차 after W=1 p95(2.643 ms)는 꼬리 성장을 포함한다. 운영은 10초 주기 worker가 꼬리를 안전 지연 + 2주기로 묶는다.
- **첫 회차 before 칸의 load1이 8.84였다.** 자체 오염 기준(load1 > 8)을 넘어 두 번째 회차(6.55~7.69)를 같은 표에 함께 두었다. 두 회차의 p50 차이는 9%(W=1)였고 방향은 같다.
- **EXPLAIN 212 ms와 pgbench p50 73~80 ms의 차이**는 같은 문장·같은 버퍼에서 나온 값이다. EXPLAIN은 병렬 워커 2로 실행됐고 pgbench 칸은 그 세션의 계획으로 60회 돌린 p50이다. 절대 시간은 계획·동시 실행에 민감하다는 뜻으로만 읽는다.

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| 구동기를 다시 써서 392k 판매자에서 before/after 방향을 재현했다 | 두 회차 p50 before 73~80 → after 0.60 ms(W=1), 288~307 → 2.57~2.58 ms(W=4), 처리량 100배 이상 | 높음(방향), 중간(절대값·2회) |
| after의 잔액 읽기는 판매자 이력이 아니라 꼬리 크기에 비례한다 | EXPLAIN 28버퍼, `entry_id` 기본 키로 1,200행(대상 116행)만 스캔. before는 62,277버퍼 | 높음(A급 카운트) |
| before의 잔액 읽기는 판매자 이력에 비례한다 | 인덱스 행 392,000, 힙 블록 61,888, 버퍼 62,277. EXP-115 R100k의 71,888과 같은 자릿수 | 높음(A급 카운트) |
| 9.7M 데이터셋의 937.6 → 1.3 ms는 이 실험이 재현하지 않았다 | 이 실험은 392k 한 점이고 9.7M은 재적재·측정하지 않았다 | 해당 없음(범위 밖) |
