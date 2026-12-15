# EXP-178: 핫 테이블 쿼리 규모별 실행 계획

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `N/A`, VU `1`, S/P `-`

- 상태: ✓ 완료 (질의 8개 측정, 변경 4건 적용, 변경 없음 5개 질의 기록)
- 날짜: 2026-12-09
- 관련:
  - [#1218](https://github.com/Neo1228/ATLAS/issues/1218)
  - [ADR-0161](../02-decisions/adr/ADR-0161-keyset-row-comparison-and-refund-partial-indexes.md)
  - 선행: [EXP-018](EXP-018-read-query-performance.md), [EXP-028](EXP-028-catalog-global-listing-sort-index.md), [EXP-057](EXP-057-checkout-recovery-index.md), [EXP-080](EXP-080-seller-statement-index.md), [EXP-112](EXP-112-queue-wakeup-lock-crossdb-alternatives.md), [EXP-115](EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md)

**결론: 질의 8개 중 3개(Q1, Q2, Q3)가 데이터 크기에 비례해 읽었고, 3M 기준 buffer를 질의 재작성 2건과 부분 인덱스 2개(V39)로 줄였다(Q1 26,763 → 10, Q2 목록 440,410 → 750, Q3 sweep 4,832 → 306, Q2 게이지 4,404 → 10). 나머지 5개는 변경 0건이며 이유와 재검토 조건을 남긴다.**

## 문제

- 수백만 행 규모에서 질의의 읽는 양이 행 수나 cursor 깊이에 비례하는지 증명한 문서는 일부 질의 대상
  - 증명 완료: 카탈로그(EXP-028, EXP-036, EXP-123), 정산서(EXP-080, EXP-115, EXP-137), 만료 sweep(EXP-079), queue 폴링(EXP-112), 결제 recovery(EXP-057), tombstone(EXP-092)
  - 증명이 없던 것: 주문 이력 keyset, 환불 표 접두사·상태 조건, 환불 대사 후보, reconciliation scan, 리뷰 gate, 구매자 hold 한도, 감사 존재 검사, 대기열 위치 계산
- 사용자 영향: 주문 목록 다음 쪽, 판매자 콘솔 claim 보상 목록, 1초 폴링과 scrape 주기 질의

## 질의 선정과 제외

- 근거: repository 41개의 `JdbcTemplate`, `@Query`, JPQL에서 SQL을 추출해 핫 표를 읽는 문장 선별
- 제외: 이미 문서화된 정산서, 만료 sweep, recovery 폴링, tombstone purge, 카탈로그

| ID | 질의 | 호출 위치 | 호출 빈도 |
|---|---|---|---|
| Q1 | 주문 이력 다음 쪽 `findSellerOrdersBefore`, `findBuyerOrdersBefore`, `findSellerReturnsBefore` | 판매자, 구매자 HTTP | 사용자 요청 |
| Q2 | claim 보상 대기 목록 `findPendingClaimCompensations`, 게이지 `countClaimRejectedByPaymentStatus`·`oldestClaimRejectedPendingAt` | 판매자 콘솔, metrics scrape | 요청, scrape마다 4+1회 |
| Q3 | 환불 대사 후보 `listPendingForProviderReconciliation` | PayPal pull 대사 | 주기, 500건씩 |
| Q4 | reconciliation drift scan `findDrifts` | `ReconciliationFindingScheduler` | 5분(기본 비활성) |
| Q5 | 리뷰 gate `findDeliveredOrderItemId` | 리뷰 작성 | 요청 |
| Q6 | 구매자 hold 한도 `findOpenHold`·`findRecentlyExpiredHeldSku` | 장바구니 checkout | 요청 |
| Q7 | 감사 존재 검사 `domain_audit_event` EXISTS | 운영자 환불 재시도 | 요청 |
| Q8 | 대기열 앞 순번 `countWaitingAhead` | 대기열 join·조회 | 요청 |

## 측정 조건

- 환경: macOS arm64 Colima, Docker `postgres:18.6`(공식 이미지, 컨테이너 CPU 2, `shared_buffers=1GB`, `work_mem=4MB`, `random_page_cost=1.1`, `jit` 기본 on), 호스트 메모리 19GB
- 스키마: 저장소의 실제 Flyway migration V1–V38을 `flyway/flyway:11` 컨테이너로 적용
- 적재: 주문 번호 i의 순수 함수로 만든 재현 가능 데이터이며 FK와 trigger는 적재 중에만 `session_replication_role=replica`로 해제
- 분포: 판매자 20,000명(r³ 편중), 구매자 2,000,000명(r² 편중), cart 70%, 상태 PAID 약 87%
- 규모: 세 규모 모두 같은 생성기로 앞 번호부터 적재

| 표 | 100k | 1M | 3M |
|---|---:|---:|---:|
| `purchase_order` | 100,100 | 1,000,100 | 3,000,100 |
| `order_item` | 149,964 | 1,500,136 | 4,500,372 |
| `payment_attempt` | 100,000 | 1,000,000 | 3,000,000 |
| `settlement_journal` | 96,954 | 969,238 | 2,907,415 |
| `order_refund_request` | 6,492 | 65,924 | 197,910 |
| `payment_refund_operation` | 6,452 | 65,884 | 197,870 |
| `order_return` | 1,033 | (미적재) | 10,316 |
| `domain_audit_event` | 35,572 | (미적재) | 356,572 |
| `admission_ticket` | 100,000 | (미적재) | 2,798,000 |

- 3M `purchase_order` 총 크기 1.35GB(heap+index), `order_item` 1.47GB, `payment_attempt` 1.03GB. 디스크 여유(16GB) 때문에 10M은 적재 0건
- 시나리오 행: INVENTORY_CLAIM_PENDING checkout 100건(그중 40건에 claim-rejected 환불: PENDING 20, UNKNOWN 10, COMPLETED 10)을 세 규모에 같이 적재
- 측정: `EXPLAIN (ANALYZE, BUFFERS, SETTINGS, FORMAT JSON)`을 질의마다 warm-up 1회 버리고 5회(3M은 7회) 실행, 실행 시간 중앙값 사용. buffer는 `shared hit+read`(read 0)
- 규모별 순서는 base 전체 → 후보 인덱스를 `CREATE INDEX CONCURRENTLY`로 생성 → `VACUUM ANALYZE` → after 측정 → 후보 인덱스 삭제
- 호스트: `measure-lock.sh`를 잡고 측정(`qplan-1m`, `qplan-3m`). 3M run2의 load1은 3.97→6.51(측정 중), 컨테이너 CPU 2개로 제한
- 시간(ms)은 맥락용이고 판정은 buffer 수와 plan 모양 기준. 3M run1과 run2의 같은 질의가 시간은 최대 1.4배 어긋남, buffer 동일

## 결과

### Q1 주문 이력 keyset의 OR 조건

- 현재 코드: `created_at < :c OR (created_at = :c AND order_id < :o)`는 index 조건이 되지 못해 최신 행부터 cursor까지 읽고 filter로 폐기(3M 중간 cursor에서 55,576행)
- 대안 A 튜플 비교 `(created_at, order_id) < (:c, :o)`: 인덱스가 두 열 모두 DESC라 그대로 index 조건. 채택
- 대안 B 범위 조건 `created_at <= :c AND (created_at < :c OR order_id < :o)`: 읽는 양은 A와 같고(RANGE 열) 문장이 더 복잡해 기각
- 판매자 1위(주문 111,150건)의 cursor 깊이별, 값은 `실행 ms / buffer`

| 질의(깊이) | 100k | 1M | 3M |
|---|---:|---:|---:|
| 1위 판매자, cursor 100 `OR` | 0.44 / 52 | 0.20 / 59 | 0.74 / 60 |
| 1위 판매자, cursor 100 `ROW` | 0.10 / 9 | 0.07 / 9 | 0.09 / 10 |
| 1위 판매자, cursor 1,000 `OR` | 2.38 / 467 | 2.66 / 482 | 2.13 / 503 |
| 1위 판매자, cursor 1,000 `ROW` | 0.10 / 8 | 0.09 / 10 | 0.11 / 9 |
| 1위 판매자, cursor 10,000 `OR` | - | 9.67 / 4,777 | 13.60 / 4,791 |
| 1위 판매자, cursor 10,000 `ROW` | - | 0.06 / 8 | 0.12 / 9 |
| 1위 판매자, 중간 cursor `OR` | 4.13 / 901 | 17.51 / 8,905 | 77.53 / 26,763 |
| 1위 판매자, 중간 cursor `ROW` | 0.09 / 9 | 0.10 / 9 | 0.13 / 10 |
| 구매자 1위, 중간 cursor `OR` | 0.51 / 47 | 2.22 / 369 | 5.10 / 1,083 |
| 구매자 1위, 중간 cursor `ROW` | 0.26 / 14 | 0.10 / 13 | 0.24 / 14 |
| 판매자 중위(1,098건), 중간 cursor `OR` | 0.20 / 26 | 1.08 / 197 | 2.80 / 563 |
| 판매자 중위, 중간 cursor `ROW` | 0.16 / 14 | 0.13 / 14 | 0.14 / 14 |

- 첫 쪽과 마지막 쪽(tail)은 `OR`도 7–31 buffer로 같다: 깊이 있는 cursor에서만 발생
- 반품 목록 `findSellerReturnsBefore`도 같은 형태이며 3M의 반품 10,316건에서 중간 cursor가 `OR` 86 buffer, `ROW` 7 buffer로 격차가 작아 형태 통일 목적의 변경
- 가장 큰 판매자의 전체 이력을 끝까지 넘기면 `OR` 형태의 쪽당 읽기는 깊이에 비례하고, `ROW`는 쪽당 9–14 buffer로 평평

### Q2 claim 보상: checkout마다 환불 표 전체 scan

- 현재 코드의 상관 서브쿼리는 checkout마다 `LIKE 'claim-rejected:' || checkout_id || '%'`로 환불 표를 거르는데, 패턴이 행마다 달라 인덱스를 못 쓰고 Seq Scan이 checkout 수(100)만큼 반복
- 대안 A: 환불 key 접두사 컬럼화(`claim_checkout_id`) + 인덱스는 스키마, backfill, 쓰기 경로 변경이 필요해 기각
- 대안 B(채택): `purchase_order(checkout_id, seller_id)` 유일 인덱스로 주문을 먼저 좁히고 `order_refund_request_order_id_idx`로 환불 조회, 접두사 `LIKE`는 필터로 유지
- 의미 검증: 3M에서 기존 질의와 재작성 질의의 결과가 100건 모두 일치(`NOT_STARTED` 60, 환불 상태 40)

| 질의 | 100k | 1M | 3M |
|---|---:|---:|---:|
| 대기 목록 limit 100, 기존 | 74.85 / 14,513 | 1,113.43 / 146,710 | 3,022.91 / 440,410 |
| 대기 목록 limit 100, `purchase_order` 경유 | 0.47 / 653 | 0.35 / 750 | 0.47 / 750 |

- 게이지 `count(*) ... LIKE 'claim-rejected:%' AND payment_refund_status = ?`는 상태 인덱스를 따라간 뒤 표에서 claim-rejected가 아닌 행을 걸러내고, `COMPLETED`는 선택도가 낮아 Seq Scan
- 부분 인덱스 `(payment_refund_status, created_at) WHERE idempotency_key LIKE 'claim-rejected:%'`(V39)는 질의 상수가 조건과 같아 Index Only Scan 선택

| 질의 | 100k base → after | 1M base → after | 3M base → after |
|---|---:|---:|---:|
| count `PENDING` | 4 → 2 | 5 → 3 | 5 → 3 |
| count `UNKNOWN` | 13 → 2 | 106 → 3 | 309 → 3 |
| count `FAILED` | 91 → 2 | 895 → 3 | 2,658 → 3 |
| count `COMPLETED` | 145 → 2 | 1,467 → 5 | 4,404 → 10 |
| `min(created_at)` 대기·불명 | 15 → 2 | 108 → 3 | 311 → 3 |

- 값은 buffer이며 게이지는 scrape마다 상태 count 3개와 oldest 1회를 읽고, 3M에서 `FAILED` 2,658 buffer가 3 buffer로 고정
- 인덱스 크기: 3M에서 80 kB(claim-rejected 행 약 600건)

### Q3 환불 대사 후보의 상태 인덱스 부재

- `WHERE refund_state IN ('PENDING','UNKNOWN') ... ORDER BY refund_operation_id LIMIT n`은 상태 인덱스가 없어 기본 키 순서로 표를 읽고, 대기 행이 소수(3M에서 312건)라 사실상 표 전체 scan
- 대안: 부분 인덱스 `(refund_operation_id) WHERE refund_state IN ('PENDING','UNKNOWN')`(V39, 32 kB)는 정렬 키가 같아 정렬 노드 0개이며 채택

| 질의(buffer) | 100k | 1M | 3M |
|---|---:|---:|---:|
| limit 100, 첫 쪽 base → after | 153 → 10 | 1,535 → 96 | 1,668 → 97 |
| limit 500, 첫 쪽 base → after | 153 → 10 | 1,535 → 101 | 4,832 → 306 |
| limit 100, prepared generic plan base → after | 176 → 10 | 1,667 → 96 | 1,668 → 97 |

- 3M에서 limit 500은 14.22 → 1.86 ms, limit 100은 13.64 → 0.68 ms이고, 남은 306 buffer는 흩어진 대기 행 312건의 힙 방문
- limit 100, limit 500, 다음 쪽, prepared generic plan 다섯 형태 모두 같은 인덱스 사용

### Q4 reconciliation scan의 음의 결과

- 세 문장의 `UNION ALL`은 refund-journal 불일치(Merge Join), 캡처 후 원장 누락(Hash Anti Join), 원장이 가리키는 attempt 누락(Hash Anti Join)이며 모두 표 전체를 한 번씩 읽어 읽는 양이 행 수에 선형

| 규모 | 실행 ms | buffer | 원장 drift 검출 |
|---|---:|---:|---:|
| 100k | 41.0 | 5,266 | 15 |
| 1M | 870.5 | 53,272 | 15 |
| 3M | 6,141.8(run1 4,326.8) | 166,075 | 56 |

- 3M에서 Hash Anti Join이 4MB `work_mem`을 넘어 temp 44,094 블록을 썼으나 `work_mem=64MB`에서도 6,485.8 ms로 불변
- 후보 `payment_attempt (attempt_id) WHERE state='CAPTURED' AND order_id IS NOT NULL`(25 MB)는 3M에서 6,141.8 → 3,750.8 ms(39% 감소)이나 큰 쓰기 표에 인덱스를 더하는 비용이 커서 기각
- 재검토 조건: scan 1회가 30초를 넘거나 scanner를 기본 활성으로 바꿀 때이며, 이때는 인덱스보다 keyset 구간 batch나 증분 scan 검토

### Q5 이후 질의의 음의 결과

| 질의 | 구매자·대상 | 100k | 1M | 3M | 판정 |
|---|---|---:|---:|---:|---|
| Q5 리뷰 gate(hit) | 주문 2,151건 구매자(비현실 상한) | 1.44 / 308 | 15.89 / 4,176 | 22.78 / 12,465 | 구매자 주문 수에 선형 |
| Q5 리뷰 gate(hit) | 주문 36건 | - | 0.73 / 116 | 1.22 / 237 | 충분 |
| Q5 리뷰 gate(hit) | 일반(주문 1–3건) | - | 0.20 / 22 | 0.23 / 25 | 충분 |
| Q6 open hold | 주문 2,151건 구매자 | 0.38 / 32 | 1.17 / 70 | 2.50 / 150 | 충분 |
| Q6 expired SKU | 주문 2,151건 구매자 | 0.58 / 68 | 5.96 / 524 | 3.72 / 1,817 | 선형, 상한 존재 |
| Q6 open hold·expired SKU | 일반 구매자 | 0.07–0.09 / 3–6 | 0.13–0.27 / 4–7 | 0.07–0.23 / 4–7 | 충분 |
| Q7 감사 존재(운영자 4,612건) | `actor` + `source_id` | - | - | 1.92 / 746 | 운영자 이벤트 수에 선형 |
| Q7 집계 키 존재 검사 | `aggregate_type`+`aggregate_id` | - | - | 0.09 / 4 | 충분 |
| Q8 대기열 앞 순번 | hot SKU 대기 40건, 만료 479,966건 | - | - | 0.04 / 1 | 충분 |
| Q8 live ticket 수 | hot SKU | - | - | 0.04 / 1 | 충분 |

- 읽는 양은 대상 구매자 또는 운영자의 행 수에 비례, 표 전체 크기와 무관
- 가장 큰 구매자(주문 2,151건)도 25 ms 이하이고 일반 구매자는 1 ms 이하여서 인덱스 추가 없이 유지
- Q5 재검토 조건: 한 구매자의 주문이 10,000건을 넘고 리뷰 요청이 초당 수십 건일 때 `order_item (product_id)` 선행 인덱스 비교
- Q7 재검토 조건: 한 운영자의 감사 이벤트가 100,000건을 넘을 때 `ix_domain_audit_event_actor`에 `source_id` 추가
- Q8: 측정은 대기 40건에 만료 479,966건이 쌓인 상태이며 대기 50,000건의 위치 질의는 [EXP-138](EXP-138-hot-sku-admission-queue-and-waiting-ux.md) H3이 측정
- Q8 튜플 비교 형태는 plan이 같아 변경 0건

## 선택과 쓰기 비용

| 변경 | 종류 | 근거 |
|---|---|---|
| `findSellerOrdersBefore`, `findBuyerOrdersBefore`, `findSellerReturnsBefore` 튜플 비교 | 질의 재작성 | Q1 |
| `findPendingClaimCompensations` `purchase_order` 경유 | 질의 재작성 | Q2 |
| `payment_refund_operation_pending_idx` | 부분 인덱스 V39 | Q3 |
| `order_refund_request_claim_rejected_idx` | 부분 인덱스 V39 | Q2 게이지 |

- 두 인덱스는 조건에 맞는 행만 담아 3M에서 32 kB와 80 kB이며, 환불 행의 상태 갱신마다 인덱스 항목이 늘어나므로 쓰기 비용을 같은 컨테이너에서 별도 측정
- 쓰기 비용 비교: 표 복사 2개(부분 인덱스 `wb_a`, 없음 `wb_b`)에 200,000행 INSERT 후 전부 `PENDING → COMPLETED` UPDATE, 3회 반복, load1 6–8

| run | INSERT A / B (s) | UPDATE A / B (s) |
|---|---:|---:|
| 1 | 6.98 / 5.58 | 5.98 / 6.54 |
| 2 | 12.18 / 11.40 | 8.06 / 5.84 |
| 3 | 7.68 / 9.55 | 9.65 / 17.22 |

- 방향이 일관되지 않고 run 사이 차이(최대 2배)가 인덱스 유무 차이보다 크므로 호스트 부하가 지배하며, 결론은 "관측 가능한 차이 없음"에 한정
- 운영 적용(V39): `CREATE INDEX IF NOT EXISTS`로 3M DB에서 1.04초(두 인덱스)이고, 더 큰 DB는 같은 이름의 `CREATE INDEX CONCURRENTLY`를 먼저 만들면 건너뜀(단독 생성 인덱스당 0.2초)
- 롤백: `scripts/db/rollback/V39__undo_refund_sweep_partial_indexes.sql`을 3M DB에서 실행해 인덱스 2개와 V39 이력 행 삭제를 확인하고 `migrate`로 재적용

## 실패 경로

| 경로 | 결과 |
|---|---|
| 새 코드 + V39 미적용(배포 순서 뒤바뀜) | 쿼리 결과는 같고 Q3·게이지만 예전처럼 느림. 테스트 실패로 감지 |
| 옛 코드 + V39 적용 | 인덱스 무시. 쿼리 결과 영향 0건 |
| 튜플 비교의 NULL | `created_at`·`order_id`는 NOT NULL이라 3값 논리 차이 0건. 같은 `(created_at, order_id)` 중복 행은 `order_id` 고유성으로 0건 |
| `CREATE INDEX CONCURRENTLY` 실패(INVALID 인덱스) | `IF NOT EXISTS`가 INVALID 인덱스도 건너뛰므로 V39 주석의 `DROP INDEX CONCURRENTLY` 후 재생성 |
| 롤백 후 앱이 새 코드 | 결과 동일, 읽는 양만 증가 |
| 재작성 질의의 의미 차이 | 3M에서 기존·재작성 결과 100건 비교 100건 일치(환불 있는 checkout 40, 없는 60) |
| 한 checkout에 환불이 여러 번(`-r1`, `-r2` 재시도) | `ORDER BY created_at DESC, refund_id DESC LIMIT 1` 유지로 최신 환불 상태. 통합 테스트가 `-r1` 접미사 행을 포함 |

## 회귀 테스트

- `HotTableReadPathIntegrationTest`(`com.atlas.schema`)는 Testcontainers PostgreSQL 18.6에서 `pg_stat_statements`로 실제 repository 메서드의 shared buffer 수를 상한과 비교하며, 시간 대신 buffer를 써서 CI 환경 영향 감소
- 변경 전 코드에서 실패: 판매자 다음 쪽 1,279 buffer(상한 200), claim 보상 목록 68,841 buffer(상한 1,000)
- V39 없이 실패: 환불 대사 sweep 1,090 buffer(상한 50), claim 게이지 566 buffer(상한 20)
- 변경 후 4건과 `ModuleBoundaryTest` 통과

## GUI: pev2 실행 계획 캡처

- 도구: `load-tests/evidence/explain-visual.sh`의 pev2 1.25.0 HTML과 Docker Playwright Chromium 1600x720 캡처(호스트 브라우저 0건)
- 데이터: 3M 규모 DB의 `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)` 중앙값 실행
- 수정 전후 모두 같은 DB, 같은 cursor, 같은 인수

### Q1 판매자 주문 다음 쪽(cursor 깊이 55,575)

수정 전(`OR` 형태, 실행 77.5 ms, 26,763 buffer, `Rows Removed by Filter` 55,576):

![Q1 before](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1221/q1-seller-keyset-before.png)

수정 후(튜플 비교, 10 buffer):

![Q1 after](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1221/q1-seller-keyset-after.png)

### Q2 claim 보상 대기 목록(limit 100)

수정 전(checkout마다 `Seq Scan order_refund_request`, 440,410 buffer):

![Q2 before](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1221/q2-claim-pending-before.png)

수정 후(`purchase_order_checkout_seller_unique` → `order_refund_request_order_id_idx`, 750 buffer):

![Q2 after](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1221/q2-claim-pending-after.png)

### Q3 환불 대사 후보(limit 500)

수정 전(Seq Scan, 4,832 buffer):

![Q3 before](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1221/q3-refund-sweep-before.png)

수정 후(`payment_refund_operation_pending_idx`, 306 buffer):

![Q3 after](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1221/q3-refund-sweep-after.png)

### Q4 reconciliation scan의 plan

![Q4 unchanged](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1221/q4-drift-unchanged.png)

| 파일 | sha256 | 해상도 | 시간 범위(KST, 2026-12-09) |
|---|---|---|---|
| `q1-seller-keyset-before.png` | `a9ee1f28db462bf6ed9ea9cd45880f4bde0b30165b913c32ed570decd3817d1b` | 1600x720 | 14:36–14:42 측정, 14:44 렌더 |
| `q1-seller-keyset-after.png` | `6ff6f2faf376d6d1ce007de8ec906613c50b8f62c533ddadf20310e59e98b99a` | 1600x720 | 14:36–14:42 측정, 14:44 렌더 |
| `q2-claim-pending-before.png` | `cc859a6bea0b3c9e73c59e2cdc945ba86da5eb8744384e2dbc4422dab87de6b3` | 1600x720 | 14:36–14:42 측정, 14:44 렌더 |
| `q2-claim-pending-after.png` | `136a5335847f4a895d4f29ee18bdfd1f0242e8bdbc66b4044b38d96eb7ed84df` | 1600x720 | 14:36–14:42 측정, 14:44 렌더 |
| `q3-refund-sweep-before.png` | `a53dc6ad19e864b1241288507e22dd2392345127c627f883b9c98c05bb364e1b` | 1600x720 | 14:36–14:42 측정, 14:44 렌더 |
| `q3-refund-sweep-after.png` | `9a0de433b226ec47377ae8ad4c5dabf20129db662dc4a494e32449222bba1679` | 1600x720 | 14:36–14:42 측정, 14:44 렌더 |
| `q4-drift-unchanged.png` | `018480b170a33a061d0166f0241ba1753b2de100190f2b88aca404ca1fa717ea` | 1600x720 | 14:36–14:42 측정, 14:45 렌더 |

- Grafana 패널: 미해당이며 앱 부하 없는 단일 세션 plan 측정이라 시계열이 없고 질의별 지표는 `EXPLAIN (BUFFERS)`의 buffer 수가 정본, 합성 그래프 0건

## 검증

- `./gradlew :atlas-application:test --tests com.atlas.schema.HotTableReadPathIntegrationTest` 4건 통과, 변경 전 코드에서 2건, V39 없이 2건 실패
- `ModuleBoundaryTest` 통과
- 측정 원자료(plan JSON, TSV)는 `experiment-artifacts.md`에 따라 저장소 밖 보관

## 한계

- 3M 주문까지만 측정(10M 미적재, 디스크 여유 16GB)했고 외삽은 추정
- 합성 데이터라 편중 분포가 운영과 다를 가능성이 있고, 가장 큰 판매자와 구매자 값은 상한 시나리오
- 측정은 warm cache(`read=0`)이며 cold cache의 디스크 I/O 측정 0건
- 실행 시간은 호스트 부하(load1 4–13)와 컨테이너 CPU 2개에 흔들려 판정은 buffer 수 기준
- Q5부터 Q8의 100k와 1M 칸 일부는 `order_return`, `domain_audit_event`, `admission_ticket`을 100k와 3M에만 적재하여 해당 칸 측정 0건
- 동시 쓰기 부하 아래의 인덱스 영향은 쓰기 비용 microbenchmark 1회(노이즈 큼)뿐
- 앱 레벨 N+1(JPA 지연 로딩)은 범위 밖이며 SQL 안의 상관 서브쿼리 반복(Q2)만 대상

## 결론

- 질의 8개 중 3개(Q1, Q2, Q3)가 규모에 비례해 읽었고, 질의 재작성 2건과 부분 인덱스 2개로 3M에서 상수 읽기(9–306 buffer)로 전환
- 나머지 5개(Q4부터 Q8)는 현재 규모에서 변경 이유가 없고 재검토 조건을 기재
- 교훈: 같은 의미의 keyset 조건도 `OR` 풀어쓰기는 index 조건이 되지 못하며, 튜플 비교는 모든 열의 정렬 방향이 같은 인덱스에서만 index 조건으로 동작

## 재현

- 하네스는 일회용이라 저장소에 미적재(`experiment-artifacts.md`)하며 방법은 아래가 전부
  1. `docker run postgres:18.6`, `flyway/flyway:11 migrate`로 V1–V38 적용
  2. 순수 함수 `seed.rnd(i, salt)=hashint8(i*64+salt)&0x7fffffff/2^31`, `seed.ts(i)=2025-01-01 + (5000*i + rnd*4000) ms`, UUIDv7 모양 id `seed.tuuid`, 판매자 `1+floor(20000*r^3)`, 구매자 `1+floor(2000000*r^2)`로 i를 100k/1M/3M까지 `generate_series`로 적재
  3. 보조 인덱스를 지우고 적재한 뒤 다시 만들고 `VACUUM (ANALYZE)`
  4. 질의마다 `EXPLAIN (ANALYZE, BUFFERS, SETTINGS, FORMAT JSON)` 6회(첫 회 버림)
