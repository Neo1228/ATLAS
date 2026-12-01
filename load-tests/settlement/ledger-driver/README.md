# 판매자 원장 최소 구동기 (EXP-144, EXP-115 재현)

EXP-115가 쓴 성능 구동기(`run_cell.sh`, `check_e.sql`, `gen_ledger.sql`)는 저장소와 git 이력에 없다.
이 디렉터리는 그중 **판매자 락 안 환불 분개의 잔액 읽기** 한 가지만 최소로 다시 만든 것이다.
ADR-0104가 채택한 "마감 행 + 꼬리"(Ae)를 before(V10 이전, 이력 전체 합산)와 after(마감 + 꼬리)로
같은 데이터에서 비교한다. 판정, 해석은 [EXP-115](../../../docs/03-experiments/EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md)와
[EXP-144](../../../docs/03-experiments/EXP-144-exp-115-ledger-driver-rewrite-and-392k-direction.md)에 있다.

## 재현하는 것 / 재지 않는 것

- 재현: 판매자 항목 392,000건(98,000 capture 분개 × 4계정)에서
  `보류 잔액 합산 + 분개 1 + 항목 3` 트랜잭션의 p50, p95가 before에서 이력에 비례하고 after에서 꼬리에 비례하는지.
- 재지 않음: EXP-115의 9,704,275행(항목 9.7M) 데이터셋과 그 `937.6 → 1.3 ms` 값
  적재, 측정이 이 창(약 45분)을 넘고, 방향 확인에는 392k 한 점으로 충분하다. EXP-144에 그 사실을 명시했다.
- 재지 않음: 정산서(S100k/S1m), capture, checkout 쓰기 칸, 성장 표 sweep, 마감 worker의 주기 비용

## 구성

| 파일 | 역할 |
|---|---|
| `schema.sql` | 측정에 쓰는 표, 함수, 트리거. 정의는 `ATLAS-application/src/main/resources/db/migration`의 V1, V7, V10에서 옮겼다 |
| `seed.sql` | 결정적 시드(대상 판매자 392,000 항목 + 배경 원장), 마감 커서, 마감 행, 시드 검사 3종 |
| `indexes.sql` | 시드 뒤에 만드는 기본 키, 인덱스(V1 정의와 같음)와 `ANALYZE` |
| `refund-before.sql` | pgbench 스크립트. 락 + 이력 전체 보류 잔액 합산 + 분개 1 + 항목 3. `@SELLER@` 자리표시자를 `run.sh`가 uuid 리터럴로 바꾼다 |
| `refund-after.sql` | pgbench 스크립트. 락 + 마감 행/꼬리 보류 잔액 + 분개 1 + 항목 3. `@SELLER@`, `@CURSOR@`를 `run.sh`가 uuid 리터럴로 바꾼다 |
| `explain-before.sql`, `explain-after.sql`, `explain-tail.sql` | `EXPLAIN (ANALYZE, BUFFERS)` — 시간 대신 버퍼 수를 1차 근거로 남긴다 |
| `reset.sql` | 셀 사이에 셀이 넣은 환불 분개, 항목을 지우고 마감 행을 다시 접는다(원장 크기 고정) |
| `run.sh` | 컨테이너 기동, 시드, 측정, 집계 |

## 실행

측정은 호스트 전체 잠금(`.omp/scripts/measure-lock.sh`)을 쥔 구간에서만 돌린다. 컨테이너는
`postgres:18.6`, `--cpus 4 --memory 6g --shm-size 1g`, `shared_buffers=2GB`, `max_wal_size=8GB`,
`checkpoint_timeout=30min`, `track_io_timing=on`. 호스트 load1과 다른 라벨 컨테이너를 셀마다 기록한다.

```bash
export DOCKER_HOST=unix://$HOME/.colima/default/docker.sock
D=load-tests/settlement/ledger-driver

# 1) 컨테이너 + 스키마 + 시드 + 인덱스 + VACUUM ANALYZE (약 4~6분)
OUT=~/atlas-ledger-driver ./$D/run.sh up

# 2) 버퍼 근거
OUT=~/atlas-ledger-driver ./$D/run.sh explain

# 3) 셀: before/after × W=1/4, 1회씩
OUT=~/atlas-ledger-driver ./$D/run.sh cells

# 4) 정리
./$D/run.sh down
```

`OUT`은 원자료(pgbench 트랜잭션 로그, EXPLAIN 출력, 셀 표)를 두는 곳이다. **저장소에 커밋하지 않는다.**
`refund-*.sql`은 pgbench 스크립트다. PG18 pgbench에는 인용 변수 치환(`:'v'`)이 없어 `@SELLER@`, `@CURSOR@`
자리표시자를 두고 `run.sh`가 uuid 리터럴로 바꿔 컨테이너에 넣는다. before는 `@SELLER@`만, after는 둘 다 쓴다.

`run.sh`가 출력하는 `cells.txt` 열은 `arm W n tps p50_ms p95_ms load1_before load1_after other_stack`이다(`n`은 트랜잭션 수).
p50, p95는 pgbench `--log`의 트랜잭션 지연(µs)을 정렬해 계산한다.

조정 변수(기본값): `SCALE=392k TAIL_ROWS JOURNALS=98000 BG_SELLERS=5000 BG_JOURNALS=200 BG_JOURNALS_TOTAL=1336220 BT=60 BW=30 AT=150 AW=80`.
`BT`/`BW`/`AT`/`AW`는 pgbench `-t`(클라이언트당 트랜잭션 수)다. before는 한 트랜잭션이 수십~수백 ms라
60/30으로 p95 표본을 확보하고, after는 꼬리 성장을 묶으려고 150/80으로 둔다(트랜잭션당 꼬리 3행).

## 규모 두 가지

`SCALE=392k`(기본)는 판매자 항목 392,000건 + 배경 4,000,000건이고, `SCALE=9.7m`은 EXP-114 데이터 규모다:
대상 판매자 4명(분개 980/9,800/98,000/980,000 → 항목 3,920/39,200/392,000/3,920,000)과
배경 판매자 5,000명(Zipf s=1.1, 합계 1,336,220 분개). 9.7m의 배경 분개는 모두 capture 모양이라
분개 수(약 2.42M)가 EXP-114(2.11M)보다 많고 항목 수는 9,700,000으로 맞춘다. EXP-114는 checkout, refund, payout
분개가 4개가 아닌 항목을 만들어 평균 4.6개였기 때문이다.

`TAIL_ROWS`(392k 기본 1,200, 9.7m 기본 200)가 꼬리 크기, `BG_JOURNALS_TOTAL`이 9.7m 배경 분개 합계다.
9.7m 셀은 대상 판매자를 `TARGET=00000000-0000-0000-0000-000001000000`(1m)로 두고 잰다.

## 데이터

- 대상 판매자: `00000000-0000-0000-0000-00000000aa00`, capture 분개 98,000건 × 4계정 = 항목 392,000건
  금액 `gross = 10000 + (i × 7919) mod 190000`, 수수료 3%, 보류 5%(EXP-114 생성기와 같은 식).
- 배경: 판매자 5,000명 × 분개 200건(모두 capture 모양). 대상 판매자가 표의 약 9%가 되게 해
  계획기 선택도와 힙 산개를 EXP-114 데이터에 가깝게 둔다. 배경의 종류 mix는 재지 않는다.
- `recorded_at`은 고정 앵커 `2026-11-30T00:00:00Z`에서 730일 안에 결정적으로 흩어진다(난수 없음)
- `entry_id`는 uuidv7 자리에 앵커 시각 48비트(`01a229c0-5400`)와 행 번호를 넣어 `recorded_at` 순서로 만든다
  환불 쓰기는 실제 기본값 `settlement_entry_next_id()`(uuidv7)를 쓰므로 새 항목이 항상 시드 항목보다 크다.
- 시드 검사: 분개별 차대 불균형 0, 항목 없는 분개 0, **마감 + 꼬리 = 전체 이력**(판매자, 계정별) 0
  4계정 중 PSP_CLEARING은 판매자 합산에 안 쓰이므로 검사는 3계정(SELLER_PAYABLE, SELLER_RESERVE, PLATFORM_FEE)이다.

## 칸

| 칸 | 트랜잭션 |
|---|---|
| `before W=1` / `before W=4` | `pg_advisory_xact_lock('settlement-payout:'+seller)` → `settlement_entry` 전체에서 보류 잔액 합산 → 환불 분개 1 + 항목 3 |
| `after W=1` / `after W=4` | 같은 락 → 마감 행 + `entry_id >= 커서`(리터럴) 꼬리 합산 → 같은 분개, 항목 |

W는 같은 판매자를 동시에 환불하는 pgbench 클라이언트 수다. 락이 트랜잭션을 직렬화하므로 W=4의
p50은 대기열 길이를 포함한다. 잔액 읽기가 짧아지면 락 점유가 줄어 W=4에서도 처리량이 오른다.

## EXP-114·115와 다른 점 (해석할 때 볼 것)

- **커서 리터럴**: after는 커서를 pgbench 변수로 받아 SQL 리터럴로 넣는다. 저장소 코드와 같은 규칙이다
  (일반 계획이 커서 선택도를 모르고 이력 전체를 읽는 것을 막는다).
- **문장 합치기**: after는 마감 행 조회와 꼬리 합산을 한 문장으로 합쳤다. 코드는 두 문장이다
  왕복 1회가 빠지므로 after에 유리한 방향이고, before도 한 문장이라 비교는 대칭이다.
- **환불 항목 분할 고정**: 구동기는 항목 3개를 고정 분할(보류 1,000 + 지급 가능 1,500)로 넣는다
  실제 코드는 읽은 보류 잔액만큼 보류에서 먼저 차감하므로, 이 데이터(보류 잔액 5억 원대, 환불 2,500원)에서는
  항목이 2개가 된다. before/after가 같은 항목 문장을 쓰므로 잔액 읽기 비교에는 영향이 없다.
- **마감 worker 미실행**: 셀 안에서 worker가 커서를 옮기지 않는다. 그래서 after의 꼬리는 셀이 넣은
  환불 항목만큼 자란다(트랜잭션당 3행). 셀이 끝나면 `reset.sql`이 지우고 다시 접어 시드 상태로 되돌린다.
  운영에서는 10초 주기 worker가 꼬리를 안전 지연 + 2주기로 묶는다.
- **표 크기**: 392k 판매자 + 배경 2M 항목이라 EXP-115의 9.7M보다 작다. before의 절대 시간은 그만큼 작고,
  before/after 비와 버퍼 수의 방향이 재현 대상이다.
- **인덱스 생성 시점**: 적재 시간을 줄이려고 기본 키, 인덱스를 시드 뒤에 만든다. 최종 상태는 V1과 같다
