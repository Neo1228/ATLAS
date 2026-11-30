# EXP-137: 정산서 조회의 병렬 질의가 같은 판매자 쓰기와 경합하는지 잰다

- 상태: ◐ 사전 등록(측정 전). 결과는 이어지는 커밋에서 채운다.
- 날짜: 2026-11-30
- 관련: [#817](https://github.com/Neo1228/ATLAS/issues/817), [ADR-0104](../02-decisions/adr/ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md), [EXP-114](EXP-114-seller-statement-projection-and-transition-signals.md), [EXP-115](EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md), [EXP-133](EXP-133-seller-ledger-lock-wait-before-after-v10.md)

## 문제 한 문장

판매자 정산서 조회의 세 문장(기간 합계·잔액·행 페이지)이 PostgreSQL 병렬 계획을 쓰는지, 그 병렬 계획이 같은 판매자의 원장 쓰기 지연·처리량을 실제로 나쁘게 만드는지. EXP-115 H8은 이 질문을 A0 상태에서 쟀지만 깨끗한 쌍이 부족해 판정하지 못했다(ADR-0104 "병렬 질의 제한 (H8)"). 이 문서는 V10(ADR-0104) 이후 상태에서 같은 질문을 사전 등록된 수치 조건으로 다시 잰다.

## 시나리오 (수치 가정)

- 문서화된 판매자 규모(EXP-115의 100k/1m 관례는 분개 수다): 핫 판매자 A = 분개 100,000건(`settlement_entry` 392,000행), 판매자 B = 분개 1,000,000건(항목 3,920,000행). 비율은 EXP-114와 같이 capture 75% / checkout 18% / refund 6% / payout 1%.
- 원장에는 배경 판매자 4,000명 × 분개 250건(항목 1,000,000행)을 함께 넣는다. 판매자가 둘뿐이면 계획기가 `seller_id = ?` 선택도를 실제(수천 판매자)와 다르게 잡아 병렬 계획을 과대평가할 수 있어서다. 합계 분개 1,510,000건, 항목 8,320,000행.
- 조회 부하: 같은 판매자에 동시 정산서 요청 4개. 요청 1회 = `REPEATABLE READ READ ONLY` 트랜잭션 안에서 앱과 같은 순서로 `sellerStatementTotals` → `sellerBalance` → `sellerStatementRows`(첫 페이지, limit 101).
- 쓰기 부하: 같은 판매자에 동시 capture 기록 4개. 1회 = `pg_advisory_xact_lock('settlement-payout:'||seller)` → 분개 1 + `PSP_CLEARING` 항목 → 잔액 읽기(마감 + 꼬리) → `SELLER_RESERVE`·`SELLER_PAYABLE` 항목 2 → COMMIT(EXP-133 드라이버와 같은 순서, capture 모양).
- 호스트: PostgreSQL 18.6 컨테이너, `--cpus 2 --memory 6g --shm-size 1g`, `shared_buffers=2GB`, `max_wal_size=8GB`, `checkpoint_timeout=30min`, `track_io_timing=on`. 셀 앞 `CHECKPOINT`, 셀 뒤 그 셀이 쓴 행 삭제 + `VACUUM`.

## 팔과 셀

- A(기본): 독자 세션 `max_parallel_workers_per_gather` 기본값(2).
- B(병렬 끔): 독자 트랜잭션 안에서만 `SET LOCAL max_parallel_workers_per_gather = 0`.
- 셀: 2초 램프 + 10초 측정. 라운드마다 A→B, B→A를 번갈아 4쌍(총 8셀/종류). 판정은 유효 쌍 ≥3개로 한다. 등록 뒤 잠금 창 제약 때문에 5쌍에서 4쌍으로 줄였다(아래 한계).
- 셀 이름: `<규모>-mix-<arm>-r<라운드>`(4독자·4쓰기), `<규모>-read-<arm>-r<라운드>`(독자만). 규모는 `100k`(판매자 A)·`1m`(판매자 B)다. 독자만 셀은 H3(수정 비용)을 잰다.
- 오염: 창 시작·끝 load1 > 8 또는 다른 `atlasexp` 라벨 스택이 떠 있으면 그 쌍을 판정에서 뺀다.
- 추가 사전 등록(측정 전, 00:05): 호스트가 이미 load1 > 8인 시간대에는 clean 쌍이 나오지 않는다. 같은 라운드의 A·B 셀은 번갈아 돌아 공변량이 상쇄되고 판정은 절대값이 아니라 쌍 비이므로, **다른 라벨 스택이 없고 같은 라운드 두 셀의 load1 최대값 비가 1.2 이하**이면 `pair_valid` 쌍으로 판정에 쓴다. 표에는 clean과 pair_valid를 나눠 적고, 결론에 어느 기준의 쌍 수를 썼는지 명시한다.

## 사전 등록한 가설과 수치 반증 조건

측정 전에 고정했다. 판정 규칙은 아래 절에 같이 고정했다.

| ID | 가설 | 반증 조건 |
|---|---|---|
| H1 계획 | 100k 또는 1m 판매자에서 기본 설정 독자의 세 문장 중 1개 이상에 병렬 노드(`Gather`/`Parallel *`)가 있다 | 두 규모 세 문장 모두 병렬 노드 0개 |
| H2 쓰기 손실 | 4독자·4쓰기 셀의 깨끗한 쌍 n≥3 중앙값에서 A의 쓰기 p95가 B의 1.25배 이상이거나 B의 쓰기 tps가 A의 1.20배 이상 | 두 비가 모두 1.10 미만 |
| H3 수정 비용 | B의 정산서 p95 / A의 정산서 p95 ≤ 1.25 (100k 판매자) | 1.25 초과 |
| H4 기제 | A의 쓰기 `lock_wait_ms` p95가 B의 1.10배 이하(락 대기가 아니라 CPU 경합) | 1.10배 초과 |
| H5 수정 효과 | H1·H2·H3을 통과해 수정을 넣으면 수정 후 같은 쌍의 쓰기 p95 비 < 1.10 | 1.10 이상 |

## 판정 규칙 (측정 전 고정)

1. H1 ∧ H2 ∧ H3 (∧ H5 확인)이면 `getSellerStatement` 읽기 트랜잭션에 `SET LOCAL max_parallel_workers_per_gather = 0`을 넣는 가장 작은 수정을 하고, 수정 전 실패·수정 후 통과하는 시험을 둔다.
2. H2의 두 비가 모두 1.10 미만이면 수정하지 않는다. 측정값을 신호로, 재검토 조건을 이 문서와 운영 문서에 남긴다.
3. 1.10~1.25(p95)/1.20(tps) 사이 중간 구간이면 수정하지 않고 경계 신호로 기록한다.
4. H1이 반증되면(병렬 계획 없음) 규모와 GUC(`min_parallel_table_scan_size`, `parallel_setup_cost`, `parallel_tuple_cost`)를 함께 적고 코드 변경 없이 종료한다.
5. 시간 값은 같은 라운드 안 A/B 쌍 비로만 판정한다. 절대값은 호스트 공변량 때문에 비교에 쓰지 않는다.

## 방법

하네스: `load-tests/settlement/statement-parallel-load.sh` (+ `statement-parallel-load-driver.sql`, `statement-parallel-load-explain.sql`). EXP-133의 `ledger-lock-wait.sh`와 같은 컨테이너·시드·셀 규약을 쓰되, 독자를 잔액 문장 하나가 아니라 **정산서 요청 전체**(세 문장 트랜잭션)로 바꾸고 arm을 병렬 GUC로 바꿨다.

- 원장 시드: 판매자 A·B와 배경 판매자에 EXP-114 비율로 분개·항목·배분을 넣는다(checkout 분개는 `seller_id` NULL + 배분 행, 나머지는 `seller_id` 지정). `session_replication_role = replica`로 적재하고, 적재 뒤 차대 불균형 0건과 판매자별 항목 수를 확인한다.
- 정확성(시간 측정 밖): 두 판매자의 30일·전체·400~370일 전 기간에 대해 세 문장 출력과 행 수를 A/B arm에서 비교해 같은지 확인하고, 원장 차대 균형을 확인한다.
- 계획 증거: `statement-parallel-load-explain.sql`이 두 판매자 × 세 문장 × (기본, 병렬 끔)의 `EXPLAIN (ANALYZE, BUFFERS)`를 남긴다. 병렬 노드 수, 계획 시간, 버퍼를 이 문서 표로 옮긴다.
- 지표: 쓰기 tps, p50·p95·p99(`total_ms`), `lock_wait_ms` 분포, 독자 문장별 ms와 요청 전체 ms, 셀별 WAL 바이트. tps 분모는 램프를 포함한 셀 벽시계라 두 arm 모두 같은 방식으로 낮게 잡히고, 판정에 쓰는 것은 arm 간 비다.

## 결과

(측정 뒤 채운다)

## 한계

(측정 뒤 채운다)
