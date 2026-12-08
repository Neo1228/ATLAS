# EXP-083: Reorder idempotency record 크기·증가·조회 측정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**상태:** 로컬 합성 데이터 측정 ,  운영 규모/부하 근거 아님 ,  연결: [Q-012](../01-requirements/requirements-index.md#assumptions-and-open-questions), [ADR-0077](../02-decisions/adr/ADR-0077-keep-reorder-idempotency-records.md), [Issue #620](https://github.com/Neo1228/ATLAS/issues/620)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 1k-10M rows |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Storage sizing; no load parameters |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 목적과 범위

- `order_reorder_request`: Reorder 요청의 `Idempotency-Key` 보존, 같은 요청 재시도의 Cart 재합산 방지
- 판단 대상: record 영구 보존 가능성, TTL 정리·Order cascade 필요성
- 측정 항목: 행당 크기, 요청당 증가량, 이 테이블 조회 쿼리, 대안 추가 비용
- 범위 밖: 부하 상황 처리량·지연

## 테이블과 접근 경로 (코드에서 확인)

- DDL: `V1__baseline.sql`의 `order_reorder_request(seller_id uuid, buyer_ref varchar(256), idempotency_key varchar(256), source_order_id uuid, confirm_merge boolean, created_at timestamptz)`. index는 PK `(seller_id, buyer_ref, idempotency_key)` 하나, FK는 `seller`·`purchase_order`(`source_order_id`) 참조, `source_order_id` index 부재
- 운영 코드 SQL: `OrderReorderRepository`의 두 문장 한정(`git grep -l order_reorder_request` 확인, 나머지 두 곳은 테스트)
  - `SELECT source_order_id, confirm_merge ... WHERE seller_id = ? AND buyer_ref = ? AND idempotency_key = ?` (PK 전체 일치)
  - `INSERT ... ON CONFLICT (seller_id, buyer_ref, idempotency_key) DO NOTHING`
- Order 삭제 기능 부재. 운영 코드 `DELETE FROM`은 계정 MFA, 인증 throttle bucket, wishlist, PayPal webhook retry 한정
- 행 잔존 조건: Reorder 성공 + Cart 합산 완료 요청. 서비스는 record 삽입과 `carts.mergeItems`를 단일 트랜잭션에서 실행, 합산 거절 시 record 롤백(통합 테스트: 409 뒤 `count(*) = 0` 확인). 같은 key 재시도와 충돌은 행 증가 0
- 같은 source Order 다른 key 요청: 각각 행. 행 수는 Order 수가 아니라 성공 Reorder 요청 수 기준 증가

## 환경·데이터·workload

- OS·DB: macOS arm64 ,  Colima Docker, PostgreSQL 18.6 image `postgres:18.6`(`PostgreSQL 18.6 (Debian 18.6-1.pgdg13+2) on aarch64`), 일회용 container 1개(실험 뒤 제거), 설정 override 부재(`shared_buffers=128MB`, `full_page_writes=on`, `wal_compression=off`, `checkpoint_timeout=5min`)
- 스키마: `V1__baseline.sql` 전체 적용 DB에서 `CREATE TABLE m (LIKE order_reorder_request INCLUDING ALL)`로 컬럼·PK 동일 복제 테이블 생성, FK는 저장 크기 무영향으로 미복제
- 데이터 profile 2종: `seller_id` 1개 고정, `source_order_id` 무작위 uuid, `confirm_merge` 10%만 true, `created_at` 1초 간격
  - typical: `buyer_ref`·`idempotency_key` 36자 UUID 문자열 로컬 profile. 실제 길이 분포는 **외부 차단**: production에서 `SELECT length(buyer_ref), length(idempotency_key), count(*) FROM order_reorder_request GROUP BY 1, 2 ORDER BY 1, 2` 집계 필요. V1은 길이별 용량 미확정, profile 범위만 근거
  - maxlen: 둘 다 252자(상한 256자 근접) 로컬 경계 profile. production 출현 여부는 **외부 차단**, 위 집계 결과 부재 시 maxlen profile의 전형값 취급 금지
- 크기 측정: `VACUUM (ANALYZE)` 뒤 `pg_relation_size`, `pg_indexes_size`, `pg_total_relation_size` 판독. 기존 1천, 1만, 10만, 100만 행의 profile별 n=1 측정 + typical 100만 행 추가 n=3 반복(입력 생성 변동 측정, 결과는 아래 EXP-105 종결 결과). 나머지 행 수와 maxlen 반복 여부는 결정: 범위 밖; 용량 판단은 100만과 1천만 typical 직접 측정으로 종결, 재검토 조건은 maxlen profile의 production p95 입력 확인 시
- 재현: [EXP-083-reorder-idempotency-retention.sql](EXP-083-reorder-idempotency-retention.sql)

## 결과

### 행당 크기 (측정, 1회씩)

| profile | 행 수 | heap | PK index | 합계(`pg_total_relation_size`) | 행당 합계 |
| --- | ---: | ---: | ---: | ---: | ---: |
| typical | 1,000 | 155,648 | 180,224 | 376,832 | 376.8 B |
| typical | 10,000 | 1,490,944 | 1,646,592 | 3,178,496 | 317.8 B |
| typical | 100,000 | 14,901,248 | 16,171,008 | 31,113,216 | 311.1 B |
| typical | 1,000,000 | 148,946,944 | 160,899,072 | 309,919,744 | 309.9 B |
| maxlen | 1,000 | 630,784 | 942,080 | 1,613,824 | 1,613.8 B |
| maxlen | 10,000 | 6,307,840 | 9,502,720 | 15,851,520 | 1,585.2 B |
| maxlen | 100,000 | 63,021,056 | 95,068,160 | 158,138,368 | 1,581.4 B |
| maxlen | 1,000,000 | 630,161,408 | 953,401,344 | 1,583,767,552 | 1,583.8 B |

- 행 한 개의 컬럼 값 크기(`pg_column_size` 평균): typical 144 B, maxlen 584 B. 행이 2 KB TOAST 기준 미만으로 별도 TOAST 저장 0
- PK index > heap(typical 1.08배, maxlen 1.51배). PK에 `buyer_ref`·`idempotency_key` 전체 포함, 무작위 key로 leaf page 미충전
- 행당 합계: 100만 행에서 typical 약 310 B, maxlen 약 1.58 KB 수렴

### 요청당 증가 (측정, typical, n = 5,000)

- 실행: typical 100만 행 테이블에서 `CHECKPOINT` 뒤 `pgbench -n -t 5000 -c 1` 단일 행 `INSERT` 5,000회(트랜잭션 5,000개, 실패 0)
- 저장 증가: `pg_total_relation_size` +1,581,056 B, 요청당 316.2 B, 위 표의 행당 합계 일치
- WAL: LSN 차이 28,662,032 B(요청당 약 5.7 KB), 연속 5,000건 추가 시 21,926,944 B(요청당 약 4.4 KB). 무작위 key로 요청마다 상이한 index leaf page 접근 → full page image 대부분 해석, `pg_walinspect` 분해 확인(아래 EXP-105 종결 결과: FPI 93%)

### 조회 (측정, typical 100만 행, 각 1회)

- Repository `find` 동형 쿼리 `EXPLAIN (ANALYZE, BUFFERS)`: `Index Scan using m_pkey`, `Index Searches: 1`, page 5개(shared hit 3 + read 2), 없는 key는 shared hit 4. 실행 시간 0.065 ms와 0.028 ms는 단일 실행과 공유 머신으로 성능 근거 제외
- seq scan 유발 운영 쿼리 0(위 접근 경로 두 문장 전부, 둘 다 PK 일치)

### 대안이 더하는 비용 (측정, typical 100만 행)

| 항목 | 값 |
| --- | --- |
| TTL 정리용 `created_at` index | 22,487,040 B(행당 22.5 B, 합계 309.9 MB 대비 +7.3%) |
| Order cascade용 `source_order_id` index | 31,563,776 B(행당 31.6 B, +10.2%) |
| TTL 정리 500행 배치, `created_at` index 미사용 | seq scan: 9,181 page read, 499,987행 필터. 90.4 ms(1회, 지연은 참고만) |
| TTL 정리 500행 배치, `created_at` index 사용 | 대상 선별 14 page(`shared hit=10 read=4`) |

- index 없는 경우 데이터 배치: 만료 대상(오래된 행)의 heap 끝 밀집, 최악 근사. 배치당 동일 읽기 뜻 아님, index 부재 시 배치당 테이블 전체 읽기 가능 상한 사례

### 정리 뒤 같은 key 재요청 (측정, 로컬 통합 테스트, n = 1, 커밋하지 않은 임시 확인)

- 임시 확인: `BuyerFlowIntegrationTest.terminalCartOrderCanBeReorderedWithCurrentCatalogAndIdempotentCartMerge`(Testcontainers PostgreSQL 18.6)에 아래를 추가 실행 후 롤백, 커밋 미포함
- 같은 key 재시도 뒤 Cart 수량 5
- `DELETE FROM order_reorder_request WHERE idempotency_key = ?`로 record 삭제, 같은 key·본문 재요청 → **HTTP 200**, 같은 SKU 수량 7(Reorder의 Cart 1회 추가 합산)
- 실패 성격: 새 Order 생성 아닌 Cart 수량 중복 합산
- 명령: `./gradlew :atlas-application:test --tests 'com.atlas.BuyerFlowIntegrationTest.terminalCartOrderCanBeReorderedWithCurrentCatalogAndIdempotentCartMerge'` → BUILD SUCCESSFUL

## 외삽과 후속 측정

- 기존 선형 외삽: 100만 행 typical 약 3.1 GB, maxlen 약 15.8 GB. typical 1천만 행은 이번 직접 측정, 결과·외삽 오차는 아래 EXP-105 종결 결과. maxlen 1천만 행은 결정: 범위 밖; 실제 길이 분포 부재로 최대값 profile 10배 확장의 정책 효용 0, 재검토 조건은 production 집계의 252자 키 p95 이상. 기존 15.8 GB 숫자는 선형 외삽 유지
- 실제 운영 key 길이 분포·Reorder 요청률은 **외부 차단**. 필요 입력: 위 길이 집계, 일별 성공 Reorder 수. 입력 전까지 V1은 record 영구 보존, local profile의 production 분포 간주 금지

## 해석과 한계

- 측정 출처: 합성 데이터, 로컬 container 1대. 운영 규모, 지연, 장애 비용 근거 아님
- 행당 크기: 입력 길이 의존. Typical 1천만 행 직접 측정은 아래 기록, 100만 행 이전 기존 측정값 삭제 금지
- bloat, autovacuum, 복제 지연은 **외부 차단**: production `pg_stat_user_tables`의 `n_live_tup`, `n_dead_tup`, `autovacuum_count`, `last_autovacuum`, `pg_stat_replication`의 `write_lag`, `flush_lag`, `replay_lag` 필요. 저장소 `git grep -n -E 'DELETE FROM order_reorder_request|UPDATE order_reorder_request' -- '*.java' '*.sql'` 결과 0건. V1은 append-only 영구 보존; 재검토 조건은 production의 `n_dead_tup > 0` 또는 `replay_lag`의 운영 SLO 초과
- 재시도 window은 **외부 차단**: 입력은 API 계약 승인 `Idempotency-Key` 재시도 기간과 만료 키 처리 규칙. 저장소 검색 Reorder TTL 설정 0건, record 삭제 뒤 같은 key 요청의 Cart 재합산 n=1 측정(line 71). V1은 record 영구 보존, TTL 정리 미실시; 재검토 조건은 계약의 유효 기간과 만료 뒤 거절 동작 명시
- 요청 빈도 제한은 **결정: 범위 밖, 배포별 proxy 정책**. 저장소 검색 `git grep -n -i -E 'limit_req|limit_conn|rate.?limit|request.rate|bucket4j' -- config compose.yaml load-tests` 0건, ADR-0048은 인증 경로 한정 proxy limiter 부재 기록. Reorder 전용 애플리케이션 limiter 부재. 대안 앱 내 고정 한도는 배포별 budget 부재로 미정; 재검토 조건은 production ingress의 Reorder route budget 확정 또는 해당 route의 429 rate-limit count 1건 이상

## EXP-105 종결 결과

- 재실행: 이 에이전트의 동일 SQL(`EXP-083-reorder-idempotency-retention.sql`, `postgres:18.6` 일회용 컨테이너, `V1__baseline.sql` 적용) 직접 실행
- container·volume: `atlasexp=t5db` 라벨, 종료 시 삭제, 도구 설치 0건
- 원자료(psql 출력): 저장소 미업로드, 집계 값은 아래 표 전부
- 호스트: 다른 실험과 공유(load average 13~19) → 크기(바이트)만 결론, 시간은 맥락

| 항목 | 유형 | 결과 |
| --- | --- | --- |
| G12 typical 1천만 행 크기와 선형 외삽 | 실행(1) | 측정 3,104,980,992 B, 외삽 3,099,197,440 B 대비 +0.19% |
| 100만 행 typical 반복(입력 생성 변동) | 실행(1) | 4회 추가, 합계 309,960,704~310,312,960 B(원래 측정 309,919,744 B 포함 5회 범위 0.13%) |
| 요청당 WAL의 FPI 해석 | 실행(1) | 아래 |
| maxlen 반복, 1천만 행 | 결정(2) | 위 측정 방법 절·외삽 절의 결정 |
| 운영 길이 분포, 재시도 window, bloat, 복제 지연 | 외부 차단(3) | 위 외삽 절의 외부 차단 문장(필요 입력·V1 동작 기재) |

### G12: 1천만 행 직접 측정

- 가설(G12): 100만 행 이후 선형 외삽(1천만 행 typical 약 3.1 GB)의 실제 측정 ±15% 이내. 반증 조건: 오차 15% 초과

| 행 수 | heap | PK index | 합계(`pg_total_relation_size`) | 행당 합계 | `created_at` index | `source_order_id` index |
| --- | --- | --- | --- | --- | --- | --- |
| 1,000,000(이번 4회) | 148,946,944 B | 160,940,032~161,292,288 B | 309,960,704~310,312,960 B | 310.0~310.3 B | 22,487,040 B | 31,563,776 B |
| 10,000,000(n=1) | 1,489,461,248 B | 1,615,077,376 B | 3,104,980,992 B | 310.5 B | 224,641,024 B | 315,441,152 B |

- 외삽: 100만 행 행당 합계 309.9 B × 10 = 3,099,197,440 B, 실제 3,104,980,992 B, +0.19%, 반증 미해당(가설 유지)
- 1천만 행: PK index = heap 1.08배(100만 행 동일), 행당 합계 310.5 B = 100만 행 310.0~310.3 B, 대안 index 크기 10배 근사 선형(`created_at` +7.2%, `source_order_id` +10.2%)
- TTL 정리 500행 배치 `EXPLAIN (ANALYZE)` 실행 시간: `created_at` index 없음 1,194 ms(100만 행 90 ms의 약 13배, 공유 호스트로 시간은 맥락), index 있음 2.7 ms
- 표본: 1천만 행 n=1(1회 25분 소요로 미반복)
- 결정: 1천만 행 초과 구간 측정 0건. 대안 1억 행. 재검토 조건: 운영 예상 보존 행 수 5천만 행 초과(typical 약 15.5 GB) 또는 행당 합계의 이 표 310.5 B 대비 10% 초과 이탈. maxlen 1천만 행(약 15.8 GB 외삽)은 위 외삽 절 결정 유지

### 요청당 WAL의 FPI 비중

- 실행: 100만 행 typical, `autovacuum=off`, 1회 `CHECKPOINT` 뒤 단일 행 `INSERT`를 `pgbench -n -t 5000 -c 1`로 5,000회, 동일 절차 1회 추가(매 회 직전 `CHECKPOINT`)
- 분해: `pg_walinspect`의 `pg_get_wal_stats`로 WAL 레코드·full page image 분리(원래 문서의 "FPI 대부분 해석, `pg_waldump` 확인 0건" 대체)

| 회 | WAL 전체 | 레코드(FPI 제외) | FPI | FPI 비중 | WAL 레코드 수 | 요청당 WAL | 요청당 FPI 제외 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | 28,613,656 B | 1,731,329 B | 26,741,176 B | 93.5% | 15,090 | 5,723 B | 346 B |
| 2 | 28,870,936 B | 1,783,702 B | 26,945,128 B | 93.3% | 15,101 | 5,774 B | 357 B |

- 해석: 원래 문서의 요청당 WAL 5.7 KB·4.4 KB는 거의 전부(93%) full page image. 무작위 key로 요청마다 다른 index leaf page를 `CHECKPOINT` 이후 최초 접근한다는 설명과 일치. 레코드 자체는 요청당 약 350 B(요청당 WAL 레코드 3개)
- 원래 두 번째 측정(4.4 KB) < 첫 측정의 이유(체크포인트 없는 연속 실행의 dirty page 증가)는 두 회 모두 `CHECKPOINT` 직후라 미재현
- 결정: "체크포인트 없이 연속 실행 시 FPI 감소" 부분은 근거 없음으로 주장 배제 재검토 조건: 복제 지연과 WAL 증가의 운영 지표 문제 발생(위 외부 차단 항목 입력 생성)

## 검증 상태

- 측정: 행당 크기 4개 행 수와 2 profile, 요청당 증가 n=5,000, 조회 1회, 1천만 행 n=1, WAL FPI 2회
- 계산: 선형 외삽 3,099,197,440 B 대비 실측 3,104,980,992 B 차이 +0.19%
- 가정: typical, maxlen 입력 길이는 로컬 profile, 운영 분포 대체 아님
- 설계상 제외: 1천만 행 초과 구간, maxlen 1천만 행, 운영 부하, 지연, TTL과 cascade 구현
- 운영 게이트: 운영 key 길이 분포, 요청률, bloat, 복제 지연은 production 집계 필요, V1 영구 보존 유지
