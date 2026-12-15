# EXP-114: 판매자 정산서 투영, 공개 계약, 전환 신호 결정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 상태: ✓ 완료
  - 환경: PostgreSQL 18.6, 단일 호스트, 합성 원장 항목 970만 행
  - 표본: 시간 칸마다 깨끗한 run 5회 또는 5쌍, 정확성/유실 주입/변이 확인 포함
- 사전 등록: 가설, 반증 조건, 판정 규칙을 첫 시간 측정 전 커밋
- 첫 커밋: `docs(experiments): EXP-114 가설과 반증 조건을 측정 전에 등록한다`, 작성 11:46, 첫 시간 측정 11:55
- 결과: 조회 투영과 덮는 인덱스 모두 미도입(A1은 H4 쓰기 비용 반증), 공개 계약 버전, 계약 시험, 전환 신호 지표 출시
- 날짜: 2026-11-27
- 관련 이슈: [#719](https://github.com/Neo1228/ATLAS/issues/719)
- 관련 실험: [EXP-045](EXP-045-settlement-balance-index.md), [EXP-080](EXP-080-seller-statement-index.md), [EXP-111](EXP-111-ledger-integrity-durability.md), [EXP-061](EXP-061-event-log-fanout-and-replay.md)
- 관련 실험: [EXP-089](EXP-089-kafka-outage-repeated.md), [EXP-091](EXP-091-kafka-first-delivery-order.md), [EXP-100](EXP-100-kafka-first-delivery-fix-real-stack.md)
- 관련 결정: [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [ADR-0100](../02-decisions/adr/ADR-0100-settlement-ledger-guards.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 9.7M ledger entries |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | pgbench tps results; no offered rate |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- 조회 / 쓰기 비용: `측정`(로컬 PostgreSQL 18.6, 합성 원장 970만 행, 칸마다 깨끗한 run 5회 또는 5쌍)
- H4 쓰기 비용 반증: `측정`(hold4 쌍 측정 5쌍, 같은 window)
- A2 / A3 / A4 비교: `측정`(A1 인덱스 위 추가 비용), A0 인덱스 위 투영 비용은 `설계상 제외`
- WAL 바이트 / 페이지 분할 / 인덱스 변형: `설계상 제외`(재검토 조건)
- 운영 분포 / 콜드 캐시: `가정`(합성 Zipf s=1.1, 데운 캐시 조건)

## 문제 한 문장

- 요청마다 판매자 원장 전체 이력 재합산(`SettlementJournalRepository.sellerBalance`)
- 같은 재합산이 `reserveBalance`(환불 분개 기록)와 `payable`(지급 예약)에서 판매자 advisory 락 보유 중 실행
- 비용의 이력 크기 비례는 4,600행(EXP-045)에서만 측정
- 판단 수치 부재: 조회 투영(EDA 검토 3.2) 필요성, 인덱스 충분성, 전환 시점

## 코드 읽기 (측정 전, 기준 `origin/main` d2c8395f)

- 정산서 조회 `SettlementServiceImpl.getSellerStatement`: `REPEATABLE READ` 읽기 전용 트랜잭션에서 질의 5개
  - 기간 합계(`sellerStatementTotals`, 분개 3갈래 + 항목 합계 + 지급), 현재 잔액(`sellerBalance`)
  - 행 한 페이지(`sellerStatementRows`), 지급 대기, 확정 합계 2개(`settlement_payout`)
- 기간 질의: `(seller_id, recorded_at, journal_id)` 범위 스캔, 비용은 기간 안 행 수에 비례(EXP-080)
- 기간 상한 부재(`from`, `to`만 검사), 전체 이력 기간 지정 시 이력 전체 읽기
- `sellerBalance`: 기간 무관, 판매자 전체 `settlement_entry`를 `(seller_id, account_code, entry_side)` 인덱스로 탐색, 힙에서 `amount_won` 읽기
- `amount_won`의 인덱스 부재로 힙 접근 잔존(EXP-045의 "Index Only Scan 가능" 기록과 다름, 이 실험의 계획으로 확인)
- 전체 이력 합산의 쓰기 경로
  - `recordRefund`: `lockSellerPayouts`(판매자 advisory 락) 뒤 `insertRefundEntries` 안의 `reserveBalance`(판매자 전체 `SELLER_RESERVE` 항목) 읽기
  - 지급 생성 `payable`: 락 안의 `sellerBalance` 읽기
- 이력 증가 → 판매자 락 보유 시간 증가(EDA 검토 T6 신호와 같은 지점)
- 원장: V7 추가 전용(UPDATE, DELETE, TRUNCATE 거절), 분개 균형은 지연 제약 트리거의 커밋 시 검사
- `recorded_at`: 모든 쓰기 경로(capture, checkout, refund, payout)가 분개와 같은 `Instant`
- `entry_id`: DB의 `uuidv7()` 기본값
- 계정 잔액 행 부재(항목 삽입만, 잔액은 합산) → Modern Treasury의 "핫 계정 잔액 행 경합"(EDA 검토 T5)은 현재 구조에 부재
- 같은 트랜잭션 투영(A2) 도입 시 그 구조 생성
- 공개 이벤트: `KafkaReservationEventPublisher.Payload`(필드 8개)가 topic 계약
- 주석의 "필드 이름을 바꾸면 소비자가 깨진다"를 고정하는 시험 부재
- 참조 소비자(`ReservationEventReferenceConsumer`, 시험 전용): `workflowId`, `aggregateVersion`, 헤더 `event-id`만 읽기
- 운영 소비자 0개, relay 기본 비활성
- 전환 신호: relay `lag_events`, `stalled_seconds`, 복구, 웹훅
- 지급 큐 최고령 항목 나이 게이지 이미 구현
- 지표 부재: 큐 표의 죽은 튜플, 크기, claim 질의 지연, 락 대기
- 지표 부재: 원장 삽입 지연, 핫 SKU 경합
- advisory 락 7곳: 판매자 지급/재고 SKU/위치/용량 조정/구매자/주문 환불/결제 환불
- 같은 `pg_advisory_xact_lock(hashtextextended(?, 0))` 꼴, DB 쪽 종류 구분 불가

## 대안

| 안 | 내용 | 쓰기 경로 변화 | 조회 정확성 |
|---|---|---|---|
| A0 | 현행 유지 | 미해당 | 정확 |
| A1 | 인덱스 조정: `settlement_entry (seller_id, account_code, entry_side) INCLUDE (amount_won)`로 잔액 질의를 Index Only Scan으로 | 항목마다 인덱스 항목이 조금 커짐 | 정확 |
| A2 | 같은 트랜잭션 투영: 항목 `AFTER INSERT` 트리거가 `(seller, account, 일)` 행을 UPSERT, 잔액은 투영 합 | 항목마다 UPSERT 1회, 같은 판매자, 일 행 경합 | 정확(같은 트랜잭션) |
| A3 | 비동기 투영: 원장 cursor 아래 항목을 접기, 잔액 = 투영 합 + 꼬리 | 꼬리 조회용 인덱스 1개 | 투영만 읽으면 지연, 투영 + 꼬리는 정확 |
| A4 | materialized view `(seller, account, 일)` + `REFRESH CONCURRENTLY` | 미해당 | 새로 고침 주기만큼 지연 |

- A3 세부: 추가 전용 원장 자체를 이벤트 로그로 사용, worker가 안전 cursor(`entry_id`의 시각 ≤ 활성 트랜잭션의 가장 이른 시작) 아래 항목을 `(seller, account, 일)`로 접기
- A3 잔액 = 투영 합 + cursor 이후 꼬리 합, 꼬리 조회용 인덱스 1개
- A3 투영만 읽기: 최대 worker 주기만큼 오래됨, 투영 + 꼬리: 정확
- A3 outbox 미도입 이유: 원장이 V7 추가 전용이라 변하지 않는 사실의 순서열, 같은 사실의 outbox 중복 기록은 사실의 두 곳(SSOT)
- EXP-061, 067의 이벤트 로그 cursor xmin 안전성 방식과 같은 위험(늦게 커밋되는 행)에 cursor 규칙 적용
- read-after-write 제약: 지급 예약(`payable`)과 환불 분개(`reserveBalance`)는 돈을 정하는 읽기라 오래된 값 사용 불가
- 근거: distributed-readiness 5절의 read-after-write 경로
- A3과 A4의 "투영만" 읽기는 이 두 경로에 사용 불가
- 사용 가능한 것은 정확한 읽기(A0/A1/A2/A3 투영 + 꼬리)

## 측정 방법 (사전 등록)

- 공통: PostgreSQL 18.6 일회용 컨테이너(라벨 `atlasexp=eps`, `shared_buffers=2GB`, 시간 측정 중 `--cpus 4`), 마이그레이션 V1~V7 적용
- 합성 원장: 목표 판매자 4명(분개 1천/1만/10만/100만 건) + 배경 판매자 5,000명(Zipf s = 1.1, 합 100만 건)
- 기간: 최근 730일 균등, 전체를 `recorded_at` 순서로 삽입, 판매자 행의 페이지 분산
- 종류 비율: capture 75%, checkout 18%(판매자 2명 배분), refund 6%, payout 1%
- 적재 후 `VACUUM (ANALYZE)`와 분개 균형 검사(0건이어야 생성기 신뢰)
- 판매자당 1천~10만 건: 현실 범위, 100만 건: 상한 스트레스
- 시간 값: `measure-lock.sh` 보유 구간만, run마다 load1과 다른 에이전트 라벨 컨테이너 기록
- 오염 표시: load1 > 12 또는 다른 라벨 스택의 CPU 사용 시각, 머리 수치 제외
- 칸마다 n = 5 run
- 읽기 `pgbench -c 1 -T 5`, 쓰기 `-T 10`
- 지연은 트랜잭션별 로그의 p50, p95
- 버퍼는 `EXPLAIN (ANALYZE, BUFFERS)` 1회(데운 캐시)

1. 조회 비용(A0, A1): N마다 질의 6개
   - `sellerBalance`, `reserveBalance`, 30일 기간 합계, 전체 이력 기간 합계
   - 행 첫 페이지, 정산서 1회 전체(REPEATABLE READ, 질의 5개)
2. 쓰기 비용
   - capture 분개(분개 1 + 항목 4, V7 트리거 켬) c = 1 배경 판매자 무작위, 같은 판매자 c = 8
   - 환불 분개(판매자 락 + `reserveBalance` + 분개 1 + 항목 3) N마다 c = 1
   - 모든 암(A0/A1/A2/A3)
3. 읽기의 쓰기 영향(A0): capture c = 4(배경 판매자), 정산서 독자 4개(N = 100만 판매자) 유무
4. 투영(A2/A3/A4)
   - 잔액 조회 지연, 재구축 시간(빈 투영을 전체 원장에서 채우는 시간)
   - A4 새로 고침 시간
5. 정확성: 무작위 흐름(1,000 분개, 판매자 20명, capture/checkout/refund/payout 혼합) 삽입 뒤 투영 잔액 = 원장 합산 여부
6. 유실 주입
   - (a) 투영 행 1개 삭제, (b) A3 cursor 아래로 늦게 커밋되는 트랜잭션(활성 트랜잭션을 연 채 worker 실행 후 커밋)
   - (c) 트리거를 끈 채 항목 1개 삽입(A2)
   - 대사 질의의 (a)(c) 지목과 (b)의 꼬리 포착 여부
7. 공개 이벤트 계약: `Payload`의 `eventType` 이름 변경 변이, 기존 Kafka 관련 시험 3개 클래스 통과 여부(문제 재현), 계약 시험 추가 뒤 같은 변이 실패 여부
8. 전환 신호 지표: 지표마다 PostgreSQL 통합 시험과 변이 확인, 표본 질의 실행 시간(`EXPLAIN ANALYZE`)

## 가설과 반증 조건 (측정 실행 전 등록)

| ID | 가설 | 반증 조건(수치) |
|---|---|---|
| H1 | A0 `sellerBalance` p50의 이력 비례: N = 100만 ≥ 50 × N = 1천 | p50 비 < 10배 |
| H2 | A0 환불 분개 p50(락 안 `reserveBalance` 포함)의 이력 비례: N = 100만 ≥ 10 × N = 1천 | 비 < 2배 |
| H3 | 독자 4개의 capture c = 4 처리량 감소 ≤ 15%(읽기의 쓰기 비차단) | 감소 > 30% |
| H4 | A1의 N ≥ 10만 `sellerBalance` p50 ≥ 2배 감소, capture c = 1 p50 증가 ≤ 10% | 개선 < 1.5배 또는 쓰기 p50 증가 > 15% |
| H5 | A2 1m 잔액 p50 ≤ 5 ms, 같은 판매자 처리량 감소 ≥ 30%(핫 행) | 같은 판매자 처리량 감소 < 10%(핫 행 예측 반증) |
| H6 | A3 합산 일치, 1m 잔액 p50 ≤ 10 ms, 쓰기 p50 A1 ±10%, 늦은 커밋 무유실 | 불일치 ≥ 1건 또는 (b) 유실 |
| H7 | 대사 질의의 주입 투영 손상 (a)(c) 전부 지목 | 하나라도 누락 |
| H8 | A4 `REFRESH MATERIALIZED VIEW CONCURRENTLY` 소요 ≥ 10초(원장 항목 약 900만 행) | ≤ 2초 |
| H9 | 현재 `Payload` 필드 이름(`workflowId`, `aggregateVersion` 외) 변경에도 기존 시험 전부 통과 | 기존 시험 하나라도 실패 |

- H6 세부: A3 투영 + 꼬리 = 모든 무작위 흐름의 A0 합산
- H6 세부: N = 100만 잔액 p50 ≤ 10 ms(꼬리 1일 이내), capture 쓰기 p50 변화 A1 대비 ±10% 이내
- H6 세부: 늦은 커밋(b) 무유실
- H8 세부: 소요 ≥ 10초(항목 약 900만 행)

## 판정 규칙 (측정 전 고정)

- 투영(A2, A3)의 기본 경로 도입 조건: A0(또는 A1 채택 시 A1)의 `sellerBalance` p95 또는 환불 분개 p95가 N = 10만에서 50 ms 초과
- 조건 미성립 시 투영 미도입, A3를 전환안으로 기록, 그 임계값을 운영 지표로 설정
- A2: H5의 같은 판매자 처리량 감소 30% 이상 시 기각(T5와 같은 핫 행의 신규 생성)
- A4: 새로 고침 10초 이상 또는 돈 확정 경로 사용 불가(오래된 값) 시 기각
- A1: H4 성립 시 V10으로 채택(인덱스 교체, 질의 결과 불변)
- 공개 이벤트: H9 성립(문제 재현) 시 계약 시험 추가, Kafka 미활성

## 결과

### 조건과 실행 상태

- 데이터: 분개 2,111,042건
- 데이터: 항목 9,704,275행(2,056 MB)
- 데이터: 배분 707,951행
- 생성기 검사: 불균형 분개 0, 항목 없는 분개 0
- 목표 판매자 항목 수: 3,920 / 39,200 / 392,000
- 최상위 판매자 항목 수: 3,920,000(이하 1k / 10k / 100k / 1m)
- 잠금 구간(`measure-lock.sh`, 태그 `eps`)
  - hold1 11:55~12:16(A0), hold2 13:23~13:47(A1)
  - hold3 13:47~14:22(A2, A3, A4)
  - hold4 14:45~14:58(A0 대 A1 쌍 측정), 14:37~14:44 첫 시도는 디스크 부족으로 무효
  - hold5 15:05~15:08(H3 원인 분리, 신호 질의 비용)
- run 줄마다 load1과 다른 라벨 컨테이너 기록, load1 > 12 run은 `contaminated-load`로 제외
- 공변량(사전 등록 외): hold2의 라벨 없는 다른 프로젝트 빌드 컨테이너(`buildx_buildkit_*`) 약 3.4코어 사용(`docker stats`, 13:34)
- load1 규칙(≤ 12)상 깨끗했으나 hold1(load1 3~7)과 다른 조건 → A0(hold1) 대 A1(hold2) 시간 비교에 부하 혼입
- 판정 근거: 부하 무관 버퍼 수(`EXPLAIN (ANALYZE, BUFFERS)`)와 같은 window 교대 쌍 측정(hold4)
- 하네스 결함 1건: 첫 칸(A0 `balance-1k` 5회, `balance-10k` 1회)의 pgbench 트랜잭션 로그 정리 실패로 앞 칸 로그 혼입(`harness-invalid` 제외)
- 수정 후 run마다 로그 삭제, 처리량(tps)은 pgbench 자체 출력이라 무영향
- 시간 칸 p95: 한 run 트랜잭션 로그 계산, 5초 run에 트랜잭션 몇 건인 1m 판매자 조회 칸은 표본 부족(n 열)

### A0: 현재 비용(hold1, run 5회)

| 칸 | 1k | 10k | 100k | 1m |
|---|---|---|---|---|
| `sellerBalance` p50 ms | 0.826(hold4 쌍 측정의 A0 인덱스 칸) | 14.410 | 240.846 | 628.163 |
| `reserveBalance` p50 ms | 0.440 | 4.948 | 186.867 | 553.739 |
| 환불 분개 트랜잭션(판매자 락 + `reserveBalance` + 분개) p50 ms | 1.448 | 5.780 | 190.751 | 998.908 |
| 30일 기간 합계 p50 ms | 3.925 | 28.799 | 332.401 | 719.564 |
| 전체 이력 기간 합계 p50 ms | 12.307 | 173.656 | 752.755 | 1958.711 |
| 행 첫 페이지(30일) p50 ms | 0.460 | 2.592 | 34.332 | 248.196 |
| 정산서 1회(질의 5개, REPEATABLE READ) p50 ms | 5.349 | 45.619 | 578.879 | 944.730 |
| 정산서 1회 p95 ms | 7.601 | 64.450 | 714.913 | 4255.173 |

- 버퍼(`EXPLAIN (ANALYZE, BUFFERS)`, 데운 캐시 1회): `sellerBalance` 1029 / 9959 / 73785 / 138633
- 1m 버퍼: `read=23,532` 포함
- 실행: 18.4 / 90.3 / 425.6 / 783.7 ms
- 10k/100k: `settlement_entry_seller_account_side_idx` 비트맵 스캔 뒤 힙을 항목당 거의 한 페이지씩 읽기
- 세부: 39,200행에 9,959 버퍼, 판매자 행의 시간순 삽입 분산
- 1m: 표의 40%라 병렬 순차 스캔

**근본 원인(측정으로 찾음)**: 30일 기간 합계의 이력 비례

- 계획: 수수료/보류 부분(`period_entries`)이 `settlement_entry`를 병렬 순차 스캔
- 스캔 규모: 1m에서 3,920,000행 읽음, 741 ms 중 대부분
- 이후 분개와 해시 조인, 기간 필터
- 원인: 기간 조건을 분개(`j.recorded_at`)에만 적용, 항목 쪽 판매자, 기간 범위 인덱스 부재
- EXP-080: 분개 쪽 갈래만 측정, 항목 쪽 갈래는 EXP-080 범위 밖(이 실험에서 측정)

| 가설 | 결과 | 판정 |
|---|---|---|
| H1 `sellerBalance` p50 1m/1k ≥ 50배 | 쌍 측정 1k p50 0.826 ms 대 1m 628.163 ms: 760배 | ✓ 지지 |
| H2 환불 분개 p50 1m/1k ≥ 10배 | 998.908 / 1.448 = 690배(반증 조건 < 2배) | ✓ 지지 |
| H3 독자 4개가 capture c = 4 처리량을 ≤ 15%만 줄임 | 7,018.0 → 709.8 tps(-89.9%) | ✗ 반증(> 30% 감소) |
| H9 `Payload` 필드 이름 변경에도 기존 시험 통과 | `eventType` → `type` 변이에서 기존 Kafka 시험 3개 클래스 8건 모두 통과 | ✓ 지지(문제 재현) |

- H3 세부 p50: 0.494 → 2.681 ms
- H3 세부 p95: 1.030 → 35.382 ms(5/5 깨끗)
- A1 window: 3,428.8 → 346.8 tps(-89.9%)
- A4 window: 6,746.5 → 670.1 tps(-90.1%)
- H3 원인: 락 대기 아닌 CPU 경합(hold5, 3회씩)
- 표본: 독자 4개(1m 판매자 정산서) + capture c = 4 동시, 0.5초마다 쓰기 세션 대기 종류 20회 표본
- `wait_event_type = Lock` 0회, 대부분 대기 미관측(CPU 실행)
- 표본 합계: CPU 40, IO 10, LWLock 4, Client 3
- 독자 병렬 질의 끔(`max_parallel_workers_per_gather = 0`)
  - 쓰기 처리량 250.2 대 846.5 tps(3.4배), 쓰기 p50 8.864 대 3.042 ms
  - 독자 처리량 0.68 대 1.38 tps
- 원인: 컨테이너 CPU 4개에 독자 4개의 병렬 작업자 2개씩 추가, 쓰기 세션의 CPU 대기
- MVCC 읽기의 쓰기 비잠금 가정은 성립, 같은 CPU 분할 비용 누락

### A1: 덮는 인덱스와 기간 조건 교체 (채택하지 않음, H4 반증)

- A1 = `settlement_entry (seller_id, account_code, recorded_at) INCLUDE (entry_side, amount_won)` 생성, 기존 `(seller_id, account_code, entry_side)` 삭제, 기간 합계의 수수료, 보류를 항목 `recorded_at`으로 절단
- 생성 17.1 s(4 CPU, 항목 970만 행), 크기 715 MB
- 결과 동일성: 판매자 4명 × 기간 2개(30일, 전체) 8칸의 기존 질의 대 새 질의 결과 행 동일(`eq_a1.sql`, 8/8 `t`)
- 버퍼와 실행 시간(데운 캐시 1회, 부하 무관 비교는 버퍼)

| 질의 | 1k A0 → A1 | 10k A0 → A1 | 100k A0 → A1 | 1m A0 → A1 |
|---|---|---|---|---|
| `sellerBalance` 버퍼 | 1,029 → 424 | 9,959 → 4,083 | 73,785 → 40,271 | 138,633 → 139,045(둘 다 순차 스캔) |
| `sellerBalance` ms | 18.4 → 1.3 | 90.3 → 7.4 | 425.6 → 86.1 | 783.7 → 836.7 |
| `reserveBalance` 버퍼 | 992 → 130 | 9,596 → 1,220 | 71,888 → 11,971 | 138,633 → 119,969 |
| `reserveBalance` ms | 3.3 → 0.3 | 30.3 → 1.2 | 271.6 → 13.1 | 511.3 → 171.5 |
| 30일 기간 합계 ms | 22.8 → 3.3 | 98.3 → 28.6 | 462.6 → 137.0 | 873.7 → 196.1 |
| 전체 이력 기간 합계 ms | 32.8 → 21.5 | 226.1 → 44.3 | 1,194.5 → 213.1 | 4,577.7 → 651.8 |

- A1 계획: 1k~100k의 잔액, 보류는 `Index Only Scan using settlement_entry_seller_account_recorded_idx`(힙 접근 없음)
- 1m 잔액: 순차 스캔 유지(판매자가 표의 40%, 계획기의 정당 선택)
- 30일 합계의 항목 갈래: 모든 N에서 Index Only Scan, 1m의 남은 순차 스캔은 `settlement_seller_allocation` 갈래(이 판매자가 배분의 25%)
- pgbench(hold2, 부하 공변량 있음, 깨끗한 run 5회)
  - `reserveBalance` p50: 100k 186.867 대 6.217 ms, 1m 553.739 대 62.787 ms
  - 환불 분개 p50: 100k 190.751 대 6.794 ms, 1m 998.908 대 65.578 ms
  - 30일 합계 p50: 100k 332.401 대 33.513 ms, 1m 719.564 대 278.205 ms
  - 전체 이력 합계 p50: 1m 1958.711 대 688.614 ms
  - 정산서 1회 p50: 10k 45.619 대 11.425 ms(3/5 깨끗), 100k 578.879 대 114.059 ms
- 같은 window 쌍 측정(hold4, 인덱스 A1 ↔ A0 교대, 칸마다 5쌍)

| 칸 | A0 인덱스 tps / p50 / p95 | A1 인덱스 tps / p50 / p95 | 변화(p50) |
|---|---|---|---|
| 잔액 1k | 1,087.0 / 0.826 / 1.333 | 2,254.7 / 0.414 / 0.609 | -50% |
| capture c = 1 | 2,663.5 / 0.324 / 0.642 | 1,836.7 / 0.411 / 1.115 | **+27%**(처리량 -31%) |
| capture c = 4 | 6,824.4 / 0.509 / 1.140 | 5,086.7 / 0.594 / 1.662 | +17%(처리량 -25%) |
| 환불 분개 100k | 4.5 / 207.646 / 296.979 | 132.9 / 7.142 / 9.920 | -97% |
| 정산서 1회 100k | 1.5 / 666.155 / 1,029.872 | 8.3 / 112.864 / 156.338 | -83% |
| 정산서 1회 1m | 0.7 / 1,523.364 / 1,560.983 | 0.9 / 903.778 / 1,507.324 | -41% |

- n: 칸마다 A0 5쌍, A1 5쌍 깨끗(load1 5.8~7.3)
- 첫 hold4 시도: 호스트 디스크 포화(Colima VM 148 GB 100%)로 인덱스 교체 실패, 54 run `invalid` 제외
- 미사용 익명 볼륨 정리(Main 승인, 102 GB 회수) 뒤 재측정
- 인덱스 크기: 이전 `(seller_id, account_code, entry_side)` 68 MB, 새 인덱스 715 MB(생성 직후)
- 이전 인덱스: 키 중복으로 B-tree 중복 제거 적용, 새 인덱스는 `recorded_at` 키 포함으로 미적용
- 쓰기 비용 증가의 유력 원인: 쓰기마다 큰 인덱스에 항목 4개 삽입(WAL, 페이지 분할 기여는 `가정`, 별도 수집 없음)

| 가설 | 결과 | 판정 |
|---|---|---|
| H4 A1이 N ≥ 10만 `sellerBalance` p50을 ≥ 2배 줄이고 capture c = 1 p50 증가 ≤ 10% | A1: 잔액 p50 감소 6.3배, 쓰기 p50 증가 27% | ✗ 반증(쓰기 p50 증가 > 15%) |

- H4 잔액 p50: 100k 240.846 대 38.073 ms(hold2, 6.3배), 1k 0.826 대 0.414 ms(쌍)
- H4 capture c = 1 p50: 0.324 대 0.411 ms(+27%, 쌍)

### A2: 같은 트랜잭션 투영 (hold3, A1 인덱스 위)

- 재구축(빈 투영을 원장 전체에서 채움) 18.2 s, 투영 2,602,618행(378 MB)
- 잔액 질의 버퍼 43~58, 실행 0.6~0.7 ms(N 무관)
- pgbench 잔액 p50: 1k 0.255, 10k 0.323, 100k 0.428, 1m 0.431 ms
- 환불 분개 p50 0.41~0.45 ms(N 무관)
- 쓰기(같은 hold3 window의 A4 칸 기준, A4는 materialized view만 추가해 쓰기 경로가 A1과 동일)
  - capture c = 1 p50 0.811 대 0.447 ms(+81%), tps 1,009.0 대 1,614.6
  - 같은 판매자 c = 8 capture: 2,450.1 대 7,345.0 tps(-66.6%)
  - 같은 판매자 c = 8 p50: 2.138 대 0.818 ms, p95: 9.602 대 2.109 ms
- 정확성(빈 DB, V1~V7 + A2 + A3, 무작위 흐름 c = 4 2000 분개 중 1998 커밋)
  - 판매자, 계정 80 키: A2 잔액 = 원장 합산(불일치 0), 일 단위 대사 불일치 0
- **교착 발견**: 무작위 흐름 2건(0.1%) 실패, c = 8, 300건 × 8에서 `deadlock failures` 10건(0.417%)
- 같은 DB에서 투영 트리거만 삭제 후 같은 부하 재실행: 0건
- 원인: 판매자 두 명의 checkout 항목을 서로 다른 순서로 삽입하는 두 트랜잭션의 투영 행 반대 순서 잠금
- 운영 코드: 배분을 `orderId` 순서로 삽입, 판매자 순서 비고정
- 유실 주입: 투영 행 1개 삭제는 대사가 1키 지목, 트리거를 건너뛴 균형 분개(복제 역할) 1건은 대사가 2키(그 분개의 계정 2개) 지목(H7)

| 가설 | 결과 | 판정 |
|---|---|---|
| H5 A2가 1m 잔액 p50 ≤ 5 ms이고 같은 판매자 c = 8 처리량을 ≥ 30% 줄임 | 잔액 p50 0.431 ms, 처리량 -66.6%, 교착 0.417% | ✓ 지지 → 판정 규칙상 기각 |

- H5 세부: 같은 판매자 c = 8, 교착 0.417%(c = 8)

### A3: cursor 비동기 투영 + 꼬리(hold3)

- 꼬리 조회 인덱스 `(seller_id, entry_id) INCLUDE (account_code, entry_side, amount_won)` 796 MB, 생성 37.9 s
- 재구축(적재 1일 전까지 접기) 17.2 s, 투영 2,599,224행(421 MB)
- 1m 판매자의 꼬리(마지막 1일) 5,087항목
- worker 1회(capture c = 4 10초 뒤 약 2만 투영 행 upsert) 0.83~1.36 s(5회)
- 잔액(투영 + 꼬리) p50: 1k 1.007, 10k 1.340, 100k 1.394, 1m 1.886 ms
- 환불 분개 p50 1.8~2.5 ms
- 쓰기 capture c = 1 p50: 0.694 ms(A4 기준 0.447, +55%, 꼬리 인덱스 추가)
- 같은 판매자 c = 8: 7,641.8 tps(A4 7,345.0, 차이 없음)
- 정확성: 무작위 흐름 뒤 투영 + 꼬리 = 원장 합산(80키 불일치 0), cursor 아래 일 단위 대사 불일치 0
- 늦은 커밋(활성 트랜잭션을 연 채 worker 실행, 4초 뒤 커밋): 불일치 0(유실 없음)
- **음성 대조**: 활성 트랜잭션을 보지 않는 단순 cursor(`now() - 1초`) 같은 상황에서 2키 어긋남(늦게 커밋된 항목이 cursor 아래로 들어가 영구 미접힘)
- 투영 행 삭제와 트리거 건너뛴 삽입은 대사가 지목

| 가설 | 결과 | 판정 |
|---|---|---|
| H6 A3 합산 일치, 1m 잔액 p50 ≤ 10 ms, 쓰기 p50 A1 ±10%, 늦은 커밋 무유실 | 불일치 0, 1m p50 1.886 ms, 늦은 커밋 유실 0, capture p50 +55% | ✗ 부분 반증(쓰기 비용 조건) |
| H7 대사가 (a)(c)를 지목 | A2: (a) 1키, (c) 2키. A3: (a) 1키, (c) 미해당 | ✓ 지지 |

- H7 세부: A3의 (a) 1키는 음성 대조의 남은 2키에 더한 값, (c)는 A3의 트리거 부재로 그 항목이 꼬리로 정상 반영

### A4: materialized view (hold3)

- 생성 11.6 s + 고유 인덱스 1.8 s
- `REFRESH MATERIALIZED VIEW CONCURRENTLY` 22.8 / 21.5 / 16.2 s(3회)
- 잔액 p50 0.37~0.51 ms
- 새로 고침 사이 최신성: 새로 고침 주기 + 16~23 s 지연

| 가설 | 결과 | 판정 |
|---|---|---|
| H8 새로 고침 ≥ 10 s | 16.2~22.8 s | ✓ 지지 → 판정 규칙상 기각 |

### 공개 이벤트 계약 (3.4)

- H9 재현 뒤 payload에 `schemaVersion`(1) 추가
- 계약 시험(`ReservationEventPayloadContractTest`, 2건): 필드 집합, JSON 형식, key
- 계약 시험: 중복 제거 헤더, ISO-8601 마이크로초, 오류 코드 없음은 명시 null
- 참조 소비자(시험 전용): 모르는 버전에서 정지
- Kafka relay 동작(전송 순서, 장애 중복)은 미재측정(EXP-089, 091, 100이 다룸)

### 전환 신호 지표 (7절)

| 신호 | 결정 | 근거 |
|---|---|---|
| 큐 표 `n_dead_tup`, 크기, 마지막 VACUUM(T1) | 옵트인 게이지로 구현 | 통계 뷰만 읽음, 질의 비용 데운 실행 1회 19.6 ms(계획 8.9 ms, 표 4개의 `pg_total_relation_size` 포함) |
| claim 지연(T1, T2) | 타이머로 구현(기본 켜짐, DB 질의 추가 없음) | 기존 claim 호출을 감쌀 뿐 |
| relay lag, stalled(T4) | 이미 있음(`relay.lag_events`, `stalled_seconds`), 임계만 문서화 | ADR-0067 |
| 판매자 락 대기(T6) | 옵트인 게이지(락 종류별)로 구현, 용도별 분리 미실시 | advisory 락 7곳이 같은 함수라 DB에서 용도 구분 불가, 질의 비용 0.3 ms(계획 0.5 ms) |
| 원장 삽입 지연(T5) | 지표 미도입 | settlement 모듈의 Micrometer 의존 부재, 주원인은 락 안 이력 합산(H2) |
| 핫 SKU 경합(T7) | 락 대기 게이지의 `transactionid`, `tuple` 종류로 간접 관찰, SKU별 지표 미도입 | SKU 라벨은 고카디널리티, 핫 SKU 측정은 EXP-042, 055, 062 |

- 원장 삽입 지연 판단: 쓰기 라우트는 `http.server.requests`가 이미 존재, 이번 측정의 원장 삽입 비용 주원인은 삽입이 아니라 락 안 이력 합산(H2), A1이 그 비용 감소

### 시험과 변이 확인

- 변경 후 통과: `ModuleBoundaryTest` 7, `DatabaseSignalMetricsIntegrationTest` 2, `PayPalWebhookRetrySchedulerMetricsTest` 6, `PaymentRecoverySchedulerTest` 10
- 변경 후 통과: `KafkaReservationEventPublisherTest` 2, `ReservationEventPayloadContractTest` 2, `PayoutDispatchSchedulerTest` 19
- 변경 후 통과: `ReservationEventConsumerKafkaIntegrationTest` 5, `ReservationEventKafkaIntegrationTest` 1
- 변경 전(`origin/main` + 새 계약 시험만): 계약 시험 2건 중 1건(필드 집합) 실패
- 오류 코드 없을 때 null을 싣는 시험: 변경 전에도 통과(현재 동작 고정 시험)
- 신호 게이지 시험: 변경 전에는 대상 클래스 부재로 컴파일 불가, 아래 변이로 확인

| 변이 | 실패한 시험 |
|---|---|
| M3 락 대기 게이지의 대기 종료 뒤 0 미복귀 | `DatabaseSignalMetricsIntegrationTest` 2건 중 1건 |
| M4 payload `schemaVersion`을 0으로 | `ReservationEventPayloadContractTest` 2건 중 1건 |
| M5 실패한 청구 집계 누락 | `PaymentRecoverySchedulerTest` 10건 중 1건 |

- A1 후보 코드: 덮는 인덱스 마이그레이션, 기간 조건 교체, 원장 점검 `ENTRY_RECORDED_AT_MISMATCH`, 그 시험
- A1 후보 검증: 변경 전 실패, 변경 후 통과
- 변이 확인: M1(인덱스 없음), M2(하한 `>`), M6(점검 무력화)
- H4 반증으로 이 PR에서 제외(삭제한 파일의 내용 참고)

## 사전 등록 규칙 평가

- 투영 기본 경로 조건: A0 잔액 또는 환불 분개 p95 > 50 ms(N = 10만)
- A0 잔액 p95 270.654 ms, 환불 분개 p95 232.065 ms → **조건 성립**
- 판정 규칙대로 투영 후보 비교, 같은 원인의 A1 무투영 해결 여부 우선 확인
- A1: 환불 분개 p95 296.979 대 9.920 ms(쌍 측정, 100k)로 조건 해소, H4(쓰기 비용) 반증
- A2: 같은 판매자 처리량 -66.6%(≥ 30%) → 규칙대로 기각
- A4: 새로 고침 16~23 s(≥ 10 s)와 돈 확정 경로 사용 불가 → 규칙대로 기각
- A1: H4 반증(capture p50 +27% > 15%) → 규칙대로 미채택
- A1의 읽기 이득(락 안 200 ms)과 쓰기 비용(0.09 ms, 처리량 -31%) 교환은 사용자 결정으로 #719에 기록
- 공개 이벤트: H9 성립 → 계약 시험 추가, Kafka 미활성

## 해석

- 문제: "조회와 쓰기의 동일 DB"가 아니라 "조회의 불필요 행, 힙 페이지 읽기"
- 30일 합계의 이력 전체 읽기: 질의 조건 결함
- 잔액 비용의 대부분: 흩어진 힙 읽기(버퍼가 항목 수와 거의 동일)
- 덮는 인덱스: 같은 원장(진실 원천 하나) 위 해결, 중복 제거 미적용 대형 인덱스로 모든 항목 삽입 비용 증가
- 읽기 감소안의 비용 이전: A1 인덱스, A2 핫 행, A3 꼬리 인덱스, 측정 범위 최소 비용은 A1
- 투영: 조회를 상수로 만들지만 각자 비용 노출
- A2: 원장에 없던 핫 행과 교착 생성
- EDA 검토 6절의 Modern Treasury(핫 계정 잔액 행 경합, 동기/비동기 분기)와 같은 구조
- ATLAS 원장의 잔액 행 부재가 장점
- A3: 정확 구현 가능(활성 트랜잭션 관측 cursor, 음성 대조의 단순 cursor는 유실)
- A3 운영 부담: worker, cursor, 대사, 꼬리 인덱스
- H3: 크게 빗나감, 원인은 락이 아니라 같은 CPU의 병렬 조회
- 판매자 조회 증가 시 쓰기 지연의 첫 원인, 처방은 투영보다 조회 비용 감소(A1), 조회 전용 연결 병렬도 제한, 읽기 replica
- 이 PR은 처방 미정, 신호(락 대기 게이지 0 + 쓰기 지연 상승 = CPU 경합)를 운영 가이드에 기록
- 공개 계약: 현재 소비자 0개, 계약 시험 가치는 "변경자의 파손 인지"
- 버전 필드는 첫 외부 소비자 이전 도입 시 비용 0

## 결정 (ADR-0103, D-182)

- 조회 투영(A2, A3, A4)과 덮는 인덱스(A1) 미도입
- 현행(A0) 유지, 운영 가이드의 판매자 이력 조회 신호를 재검토 조건으로
- A1의 읽기, 쓰기 교환은 #719에서 사용자 결정
- 공개 payload에 `schemaVersion`과 계약 시험, relay는 옵트인 유지
- claim 지연 타이머(기본 켜짐), DB 통계 게이지(옵트인), 임계값은 운영 가이드 "EDA 전환 신호" 표

## 한계

- 단일 호스트, 합성 분포(판매자 Zipf s = 1.1, 730일 균등, 종류 비율 고정)
- 운영 분포의 판매자 편중, 계절성 상이
- hold2의 잠금 밖 부하(빌드 컨테이너 약 3.4코어)로 A0 대 A1 시간 비교 일부 혼입, 판정에 버퍼 수와 hold4 쌍 측정 사용
- A2, A3, A4: A1 인덱스 상태에서 측정(채택 후보 위 추가 비용), A0 인덱스 위 투영 비용은 `설계상 제외`(후보 비교는 채택 조건인 A1 인덱스 위에서 수행)
- 데운 캐시, 1m 판매자 잔액의 `read` 버퍼 혼입, 콜드 캐시 지연: `설계상 제외`(측정 조건은 데운 캐시)
- A2 교착: pgbench 무작위 흐름(판매자 20명) 재현, 실제 서비스 흐름은 `설계상 제외`(pgbench 무작위 흐름으로 대체), 운영 코드의 `orderId` 순서 배분은 코드 읽기
- 신호 임계값: 측정이 아닌 설정값(autovacuum 기본 scale factor, `lock_timeout`, `idle_in_transaction_session_timeout`, 폴링 간격)과 외부 사례의 `✓ 결정(가정)`
- A1 쓰기 비용: 쌍 측정 5쌍(c = 1, c = 4), 원인(인덱스 크기, 중복 제거 부재)은 크기 비교 추정
- WAL 바이트, 페이지 분할, INCLUDE 없는 변형과 계정별 부분 인덱스: `설계상 제외`(재검토 조건)
- 이 PR은 마이그레이션 미추가(배정 V10 미사용)

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| 판매자 잔액, 보류 잔액, 환불 분개 비용의 판매자 이력 비례 | A0 표(H1, H2), 버퍼 | 상(로컬 합성) |
| 30일 정산서 합계의 이력 전체 읽기 | A0 계획(`period_entries` 순차 스캔) | 상 |
| A1(인덱스 + 조건 교체)의 결과 불변 | 8/8 동일, 경계 시험, 변이 M2 | 상 |
| A1의 1k~100k 잔액, 보류 Index Only Scan 전환과 환불 분개 p50 약 29배 감소 | A1 계획, 버퍼, 쌍 측정 | 상(로컬 합성) |
| 덮는 인덱스(A1)의 쓰기 p50 약 27% 증가 | hold4 쌍 측정(5쌍, 같은 window) | 중(단일 호스트, 원인은 인덱스 크기 추정) |
| A2의 같은 판매자 처리량 감소와 교착 생성 | hold3, corr(트리거 유무 대조) | 상(로컬) |
| A3 cursor의 늦은 커밋 무유실(단순 cursor는 유실) | corr 2, 2n | 중(1회 재현) |
| 기존 시험의 공개 payload 이름 변경 미탐지, 계약 시험의 탐지 | H9 변이, 계약 시험, 변이 M4 | 상 |
| 신호 게이지의 실제 PostgreSQL 값 읽기와 대기 종료 뒤 0 복귀 | `DatabaseSignalMetricsIntegrationTest`, 변이 M3 | 상 |

## 삭제한 파일의 내용

- 측정 구동 파일은 저장소 미업로드(실험 산출물 기준), 재현 내용을 여기 기록, 원본은 작업 폴더 밖에만 잔존

### 합성 원장 생성기

```sql
SET session_replication_role = replica;
CREATE TEMP TABLE gen_seller(seller_id uuid PRIMARY KEY, n int NOT NULL);
INSERT INTO gen_seller VALUES
  ('00000000-0000-0000-0000-000000001000', 1000), ('00000000-0000-0000-0000-000000010000', 10000),
  ('00000000-0000-0000-0000-000000100000', 100000), ('00000000-0000-0000-0000-000001000000', 1000000);
WITH z AS (SELECT g, 1.0 / power(g, 1.1) w FROM generate_series(1, 5000) g), s AS (SELECT sum(w) tw FROM z)
INSERT INTO gen_seller SELECT ('10000000-0000-0000-0000-' || lpad(g::text, 12, '0'))::uuid,
  greatest(1, round(1000000 * w / tw))::int FROM z, s;
CREATE TEMP TABLE gen_journal AS
SELECT s.seller_id, i,
       CASE WHEN i % 100 < 75 THEN 'C' WHEN i % 100 < 93 THEN 'K' WHEN i % 100 < 99 THEN 'R' ELSE 'P' END AS kind,
       now() - random() * interval '730 days' AS recorded_at, (10000 + floor(random() * 190000))::bigint AS gross,
       ('10000000-0000-0000-0000-' || lpad((1 + floor(random() * 5000))::int::text, 12, '0'))::uuid AS other_seller
FROM gen_seller s, generate_series(1, s.n) i;
-- journal_id = uuidv7(recorded_at - now()). 분개를 recorded_at 순서로 넣는다.
-- capture(C): 수수료 3%, 보류 5%, 항목 4개(PSP_CLEARING 차변 = 판매자 + 수수료 + 보류).
-- checkout(K): 이 판매자 gross + 다른 판매자 gross/2 배분, 판매자마다 capture 모양 항목 4개.
-- refund(R): gross/4, PSP_CLEARING 대변 = SELLER_RESERVE 차변(gross/8) + SELLER_PAYABLE 차변(나머지).
-- payout(P): SELLER_PAYABLE 차변 = PSP_CLEARING 대변 = gross.
RESET session_replication_role;
VACUUM (ANALYZE) settlement_journal, settlement_entry, settlement_seller_allocation;
```

- 검사 질의: 분개별 차변 합 ≠ 대변 합 건수, 항목 없는 분개 건수(둘 다 0)
- 적재 8분 13초

### 채택하지 않은 A1 후보 코드(작업 중 생성, H4 반증으로 삭제)

- 마이그레이션(배정 번호 V10, 이 PR은 마이그레이션 미추가): `CREATE INDEX IF NOT EXISTS settlement_entry_seller_account_recorded_idx ON settlement_entry (seller_id, account_code, recorded_at) INCLUDE (entry_side, amount_won); DROP INDEX IF EXISTS settlement_entry_seller_account_side_idx;`
- `SettlementJournalRepository.sellerStatementTotals`의 `period_entries`: `FROM settlement_entry e JOIN settlement_journal j USING (journal_id) WHERE e.seller_id = ? AND j.recorded_at >= ? AND j.recorded_at < ?`를 `FROM settlement_entry e WHERE e.seller_id = ? AND e.account_code IN ('PLATFORM_FEE', 'SELLER_RESERVE') AND e.recorded_at >= ? AND e.recorded_at < ?`로(항목과 분개의 `recorded_at` 동일 가정, 모든 쓰기 경로가 같은 `Instant`)
- 그 가정의 원장 점검: `SELECT 'ENTRY_RECORDED_AT_MISMATCH' AS check_name, count(*) AS violations FROM settlement_entry e JOIN settlement_journal j USING (journal_id) WHERE e.recorded_at <> j.recorded_at;`
- 시험 `SellerLedgerReadIndexIntegrationTest`(3건): 인덱스 정의, 잔액, 기간 질의 계획의 인덱스 사용
- 경계 시험: `[from, to)` 범위에 분개와 항목을 from/to - 1µs 지점에 삽입, 수수료/보류 합과 행 질의의 경계 일치 여부
- 재작성 시 위 문장으로 재생성(작업 중 커밋은 PR 전에 병합, 이력 미잔류)
- 마이그레이션 번호는 그때 비어 있는 번호 사용

### 측정 구동

- 컨테이너: `postgres:18.6`, `--cpus 2 --memory 6g --shm-size 1g`
- 설정: `-c shared_buffers=2GB -c max_wal_size=8GB -c checkpoint_timeout=30min -c track_io_timing=on`
- 잠금 구간 동안 `docker update --cpus 4`, V1~V7 적용
- 칸 하나: `pgbench -n -M prepared -c <c> -j <c> -T <초> -D seller=<uuid> -D from=<시각> -D to=<시각> -f <스크립트> --log`
- 결과 열: 암, 칸, run, c
- 결과 열: tps, p50 ms, p95 ms, 트랜잭션 수
- 결과 열: load1(전/후), 다른 라벨 컨테이너, 상태(load1 > 12면 `contaminated-load`)
- p95 ms: 트랜잭션 로그의 지연 열 정렬
- 읽기 스크립트: `SettlementJournalRepository`의 질의 문장 그대로(매개변수만 pgbench 변수)
- 정산서 1회: `BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY` + 기간 합계 + 잔액 + 행 21개 + 지급 합계 2개 + `COMMIT`
- 쓰기 스크립트 capture: 분개 1(배경 판매자 무작위) + 항목 4(V7 트리거 켬), 같은 판매자 = 1m 판매자 고정
- 쓰기 스크립트 환불: `pg_advisory_xact_lock(hashtextextended('settlement-payout:' || seller, 0))` + 보류 잔액 합산 + 분개 1 + 항목 3
- 쓰기 칸 사이: 적재 시각 이후 행 삭제와 `VACUUM`(원장 크기 고정, 복제 역할로 V7 트리거 우회)
- 독자 영향: 정산서 스크립트를 1m 판매자로 c = 4, 14초 백그라운드 실행 2초 뒤 capture c = 4 10초
- A2 DDL: `settlement_seller_day_balance(seller_id, account_code, business_day, credit_won, debit_won, entry_count, PK 앞 세 열)` + 항목 `AFTER INSERT ... WHEN (NEW.seller_id IS NOT NULL)` 트리거의 `INSERT ... ON CONFLICT DO UPDATE` 누적
- A3 DDL: 같은 모양의 `settlement_seller_rollup`, 단일 행 cursor `settlement_rollup_cursor(entry_id uuid)`, 꼬리 인덱스 `settlement_entry (seller_id, entry_id) INCLUDE (account_code, entry_side, amount_won)`
- A3 worker 1회: `next := uuidv7 하한(least(활성 client 트랜잭션의 min(xact_start), now()) - 1초)`
- A3 worker 접기: `entry_id ∈ [prev, next)` 항목을 판매자, 계정, 일로 접어 upsert, cursor = next(한 트랜잭션)
- A3 잔액 = 투영 합 + `entry_id >= cursor` 꼬리 합
- A4 DDL: 같은 집계의 materialized view + 고유 인덱스, `REFRESH MATERIALIZED VIEW CONCURRENTLY`
- 정확성: 빈 DB에 V1~V7 + A2 + A3(checkout, payout 분개의 외래 키 대상 표 미생성, 두 외래 키만 제거)
- 무작위 흐름: 판매자 20명, capture 60 / checkout 20 / refund 15 / payout 5%
- 조건: c = 4로 2,000건 삽입하는 동안 worker 50 ms 간격 실행
- 비교 질의: 판매자, 계정별 원장 합산 대 A2 합 대 A3(투영 + 꼬리) 합
- 일 단위 대사: 대변, 차변, 건수
- 쌍 측정(hold4): 같은 잠금 구간에서 인덱스 A1 ↔ A0 교체(생성 + 삭제 + `VACUUM ANALYZE`)
- 칸 5개: 잔액 1k, capture c = 1, capture c = 4, 환불 100k
- 칸 5개: 정산서 100k, 1m
