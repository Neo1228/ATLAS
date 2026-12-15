# 판매자 원장 최소 구동기 (EXP-144, EXP-115 재현)

EXP-115 성능 구동기(`run_cell.sh`, `check_e.sql`, `gen_ledger.sql`)는 저장소와 git 이력에 부재. 이 디렉터리는 그중 **판매자 락 안 환불 분개의 잔액 읽기** 1개만 최소 재구성

ADR-0104의 "마감 행 + 꼬리"(Ae)를 before(V10 이전, 이력 전체 합산)와 after(마감 + 꼬리)로 같은 데이터에서 비교. 판정과 해석은 [EXP-115](../../../docs/03-experiments/EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md)와 [EXP-144](../../../docs/03-experiments/EXP-144-exp-115-ledger-driver-rewrite-and-392k-direction.md) 문서

## 재현하는 것 / 재지 않는 것

- **재현**: 판매자 항목 392,000건(98,000 capture 분개 × 4계정)의 `보류 잔액 합산 + 분개 1 + 항목 3` 트랜잭션
  - before p50·p95는 이력 비례, after는 꼬리 비례 확인
- **재지 않음**: EXP-115의 9,704,275행(항목 9.7M) 데이터셋과 `937.6 → 1.3 ms` 값
  - 적재·측정이 이 window(약 45분) 초과
  - 방향 확인에는 392k 1점으로 충분, EXP-144에 명시
- **재지 않음**: 정산서(S100k/S1m), capture, checkout 쓰기 칸
- **재지 않음**: 성장 표 sweep, 마감 worker 주기 비용

## 구성

| 파일 | 역할 |
|---|---|
| `schema.sql` | 측정용 표, 함수, 트리거. 정의는 `ATLAS-application/src/main/resources/db/migration`의 V1, V7, V10에서 이전 |
| `seed.sql` | 결정적 시드(대상 판매자 392,000 항목 + 배경 원장), 마감 커서, 마감 행, 시드 검사 3종 |
| `indexes.sql` | 시드 뒤 생성하는 기본 키·인덱스(V1 정의와 동일)와 `ANALYZE` |
| `refund-before.sql` | pgbench 스크립트. 락 + 이력 전체 보류 잔액 + 분개 1 + 항목 3. `@SELLER@` UUID 치환 |
| `refund-after.sql` | pgbench 스크립트. 락 + 마감 행/꼬리 잔액 + 분개 1 + 항목 3. 자리표시자 2개 UUID 치환 |
| `explain-before.sql`, `explain-after.sql`, `explain-tail.sql` | `EXPLAIN (ANALYZE, BUFFERS)` — 시간 대신 버퍼 수 1차 근거 |
| `reset.sql` | 셀 사이의 환불 분개·항목 삭제, 마감 행 재접기(원장 크기 고정) |
| `run.sh` | 컨테이너 기동, 시드, 측정, 집계 |

## 실행

- **측정 조건**: 호스트 전체 잠금(`.omp/scripts/measure-lock.sh`) 구간에서만 실행
- **컨테이너**: `postgres:18.6`, `--cpus 4 --memory 6g --shm-size 1g`
- **PostgreSQL 설정**: `shared_buffers=2GB`, `max_wal_size=8GB`, `checkpoint_timeout=30min`, `track_io_timing=on`
- **기록 항목**: 호스트 load1과 다른 라벨 컨테이너를 셀마다 기록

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

- **`OUT`**: 원자료(pgbench 트랜잭션 로그, EXPLAIN 출력, 셀 표) 경로, 저장소 미커밋
- **`refund-*.sql`**: pgbench 스크립트
- **자리표시자**: PG18 pgbench 인용 변수 치환(`:'v'`) 부재
  - `@SELLER@`, `@CURSOR@` → `run.sh`가 uuid 리터럴 치환 후 컨테이너 주입
  - before는 `@SELLER@`만, after는 둘 다 사용
- **`cells.txt` 열**: `arm W n tps p50_ms p95_ms load1_before load1_after other_stack`, `n`은 트랜잭션 수
- **p50·p95**: pgbench `--log` 트랜잭션 지연(µs) 정렬 계산

- **조정 변수(기본값)**: `SCALE=392k TAIL_ROWS JOURNALS=98000 BG_SELLERS=5000 BG_JOURNALS=200 BG_JOURNALS_TOTAL=1336220 BT=60 BW=30 AT=150 AW=80`
- **`BT`/`BW`/`AT`/`AW`**: pgbench `-t`(클라이언트당 트랜잭션 수)
- **before**: 트랜잭션 수십~수백 ms, 60/30으로 p95 표본 확보
- **after**: 꼬리 성장 억제, 150/80(트랜잭션당 꼬리 3행)

## 규모 두 가지

- **`SCALE=392k`(기본)**: 판매자 항목 392,000건 + 배경 4,000,000건
- **`SCALE=9.7m`**: EXP-114 데이터 규모
  - 대상 판매자 4명: 분개 980/9,800/98,000/980,000
  - 대상 판매자 항목 1: 3,920/39,200
  - 대상 판매자 항목 2: 392,000/3,920,000
  - 배경 판매자 5,000명 Zipf s=1.1
  - 배경 분개 합계 1,336,220
  - 9.7m 배경 분개는 모두 capture 모양
  - 분개 수 약 2.42M(EXP-114 2.11M보다 많음), 항목 수 9,700,000 일치
  - EXP-114는 checkout/refund/payout 분개 4개가 아닌 항목으로 평균 4.6개
- **`TAIL_ROWS`**: 392k 기본 1,200, 9.7m 기본 200 — 꼬리 크기
- **`BG_JOURNALS_TOTAL`**: 9.7m 배경 분개 합계
- **9.7m 셀**: 대상 판매자 `TARGET=00000000-0000-0000-0000-000001000000`(1m), 측정

## 데이터

- **대상 판매자**: `00000000-0000-0000-0000-00000000aa00`, capture 분개 98,000건 × 4계정 = 항목 392,000건
  - 금액 `gross = 10000 + (i × 7919) mod 190000`, 수수료 3%, 보류 5%(EXP-114 생성기와 같은 식)
- **배경**: 판매자 5,000명 × 분개 200건(모두 capture 모양)
  - 대상 판매자 표의 약 9% → 계획기 선택도·힙 산개를 EXP-114 데이터에 근접
  - 배경 종류 mix 미측정
- **`recorded_at`**: 고정 앵커 `2026-11-30T00:00:00Z`에서 730일 안 결정적 분산(난수 미사용)
- **`entry_id`**: uuidv7 자리에 앵커 시각 48비트(`01a229c0-5400`)와 행 번호, `recorded_at` 순서
  - 환불 쓰기는 실제 기본값 `settlement_entry_next_id()`(uuidv7), 신규 항목 > 시드 항목
- **시드 검사**
  - 분개별 차대 불균형 0, 항목 없는 분개 0, **마감 + 꼬리 = 전체 이력**(판매자, 계정별) 0
  - 4계정 중 PSP_CLEARING은 판매자 합산 미사용, 검사는 3계정(SELLER_PAYABLE, SELLER_RESERVE, PLATFORM_FEE)

## 칸

| 칸 | 트랜잭션 |
|---|---|
| `before W=1` / `before W=4` | `pg_advisory_xact_lock('settlement-payout:'+seller)` → `settlement_entry` 전체 보류 잔액 합산 → 환불 분개 1 + 항목 3 |
| `after W=1` / `after W=4` | 같은 락 → 마감 행 + `entry_id >= 커서`(리터럴) 꼬리 합산 → 같은 분개, 항목 |

- **W**: 같은 판매자 동시 환불 pgbench 클라이언트 수
- **W=4 p50**: 락 직렬화로 대기열 길이 포함
- **잔액 읽기 단축**: 락 점유 감소, W=4 처리량 상승

## EXP-114·115와 다른 점 (해석할 때 볼 것)

- **커서 리터럴**: after는 커서를 pgbench 변수로 받아 SQL 리터럴 주입, 저장소 코드와 같은 규칙
  - 일반 계획의 커서 선택도 미인지·이력 전체 읽기 방지
- **문장 합치기**: after는 마감 행 조회·꼬리 합산을 1문장으로, 코드는 2문장
  - 왕복 1회 감소 → after 유리, before도 1문장이라 비교 대칭
- **환불 항목 분할 고정**: 구동기는 항목 3개 고정 분할(보류 1,000 + 지급 가능 1,500)
  - 실제 코드는 읽은 보류 잔액만큼 보류에서 선차감
  - 이 데이터(보류 잔액 5억 원대, 환불 2,500원)에서는 항목 2개
  - before/after 같은 항목 문장, 잔액 읽기 비교 영향 0
- **마감 worker 미실행**: 셀 안 worker는 커서 미이동
  - after 꼬리는 셀의 환불 항목만큼 성장(트랜잭션당 3행)
  - 셀 종료 시 `reset.sql`이 삭제·재접기, 시드 상태 복원
  - 운영은 10초 주기 worker가 꼬리를 안전 지연 + 2주기로 억제
- **표 크기**: 392k 판매자 + 배경 2M 항목, EXP-115 9.7M 대비 소규모
  - before 절대 시간 비례 축소, before/after 비·버퍼 수 방향이 재현 대상
- **인덱스 생성 시점**: 적재 시간 단축 위해 기본 키·인덱스를 시드 뒤 생성, 최종 상태는 V1 동일
