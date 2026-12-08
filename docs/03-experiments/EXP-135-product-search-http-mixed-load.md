# EXP-135: 검색 SQL 이득 HTTP 부하 측정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `25 rps search; 25 writes/s`, VU `SEARCH_VUS 8 / max 24`, S/P `P2/S2`

- 상태: ✓ 완료(단일 호스트 1회, 체크리스트 기준 C급)
- 날짜: 2026-11-30
- 관련:
  - [#809](https://github.com/Neo1228/ATLAS/issues/809), [PR #792](https://github.com/Neo1228/ATLAS/pull/792)
  - [EXP-126](EXP-126-product-search-common-gram-top-tier.md), [EXP-123](EXP-123-product-search-candidate-pruning-at-scale.md)
  - [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md)

**결론: HTTP 검색 p95 78.3 ms로 A2의 DB-only p95 129.6 ms 미만(H1 반증 실패). 동시 쓰기 25 unit/s에서 p95 67.7 ms, 1.5배 상승 0건(H2 반증 실패). 차이 −10.6 ms는 F6 기준 미만이라 쓰기 간섭 크기 미해석.**

## 문제

- EXP-126은 `ProductRepository.searchPublic` SQL만 `EXPLAIN ANALYZE`로 재서 상품 10만에서 p50 3.4 ms / p95 53.5 ms(이전 A2는 20.4 / 129.6 ms)를 얻고 S를 채택
- 그런데 HTTP 검색 경로는 그 SQL 외에 쿼리 두 개를 더 내고 동시 상품 쓰기와 함께 동작 → 그 이득이 `GET /api/products/search?q=` 응답 지연으로 남는지는 이 실험 전까지 측정 0건
- 상품/SKU 변경이 같은 시간에 돌 때도 이득이 남는지도 측정 0건

## 측정 조건

측정 전에 연 이슈 #809에 arm과 반증 기준을 고정. 지표나 판정 기준의 결과 뒤 변경 0건

### arm과 파라미터

| arm | 검색 | 쓰기 | 목적 |
|---|---|---|---|
| warm | 25 rps, 8 s | 0 | JVM, 서버 준비 문장, 계획 warm(표 제외) |
| A `search` | 25 rps, 30 s | 0 | HTTP 검색 기준선 |
| B `mix` | 25 rps, 30 s | 25 unit/s, 30 s | 동시 상품 상태, SKU 가격 변경 |

- 카탈로그: EXP-123/126과 같은 시드 파일(`atlas-application/src/test/resources/search/product-search-relevance.sql`, `load-tests/catalog-search/product-search-scale.sql`)로 합성 10만 + 고정 120개
- 질의: `search_fixture_query`의 64개 라벨 질의 / `limit=5` / 가격 조건 0건 — EXP-126의 DB p50/p95와 같은 질의 집합 / 규모 / limit
- 쓰기: 상품 쓰기 엔드포인트가 JWT를 요구하므로(`ApiSecurityConfiguration.java:63-72`), 앱이 내는 것과 같은 단일 행 UPDATE를 psql 한 세션에서 실행
  - 짝수 unit: `seller_sku.price_won` 변경
  - 홀수 unit: `product.status`와 `product_listing_projection` 상태, `updated_at` 변경
  - 각 문장 autocommit, 사이에 `pg_sleep`. 30 s × 25/s = 750 unit, 대상은 카탈로그의 `md5('catalog:'||i)` 상품 200개
- 순서: warm → A, 이어 B
- B의 쓰기 churn이 A를 오염시키지 않게 A를 먼저 측정
- 반복 1회

### 가설과 반증 기준

| 가설 | 반증 기준(하나라도 해당하면 기각) |
|---|---|
| H1. EXP-126의 SQL 이득이 HTTP에서도 잔존 | A p95 ≥ 130 ms. A2 DB-only p95 129.6 ms의 보수적 기준 |
| H2. 동시 쓰기의 그 이득 억제 0건 | B p95 > 1.5 × A p95 **그리고** B−A > 30 ms. 또는 B 오류율 ≥ 0.1% |

- H1 기준은 "HTTP에서도 A2의 SQL 단독보다 빠르다"는 보수적 형태이고, A2도 앱, 일반 계획에서 더 느려지므로 진짜 비교 기준은 더 높은 값. 반증은 "HTTP 이득을 주장할 수 없다"는 뜻

보조 판정:

- F4 쓰기 유효성: 변경 unit < 기대의 90%
- F5 검색 부하 유효성: `dropped_iterations > 0` 또는 요청 수 < 98%
- F6 해석 불가: A/B p95 차이 < 15 ms, 반복 1회라 노이즈 폭은 측정 0건

### 측정 절차

- 한 시간 window 안에서 호스트 전체 측정 잠금(`.omp/scripts/measure-lock.sh`)을 잡고 스택 기동, 시드, arm, teardown을 모두 그 안에서 수행. window의 시작과 끝에 load1과 라벨 붙은 다른 evidence 스택 유무를 기록
- 시드 뒤 `VACUUM ANALYZE product, product_channel_availability, seller_sku, product_listing_projection`
- k6는 앱과 같은 Docker VM 안에서 실행. 25 rps에서 `dropped_iterations`가 0인지로 생성기 유지 여부를 확인

#### 환경

- 호스트: Apple M3 Pro / 11 vCPU / 18 GiB. Colima VM 8 vCPU, 12.9 GiB(앱 / DB / k6 / 관측이 같은 VM)
- 커밋: `bb2f5233`(origin/main, 앱 이미지 `atlas-application:ev-bb2f52332c49`)
- 앱: Spring Boot, JDK 25 빌드, Tomcat max 스레드 40(`application.yml:10`), Hikari 풀 10(설정에 `maximum-pool-size` 없음 → 기본값)
- DB, 도구: PostgreSQL 18.6, Grafana k6 2.3.0(compose 고정)
- 시드: 합성 100000 개 + 고정 120 개. `pg_stat_user_tables` 델타는 arm 앞뒤로 `pg_stat_force_next_flush()` 뒤 1초 대기 후 독취

## 결과

### 단계 시간과 window 상태

| 단계 | 초 |
|---|---:|
| `stack.sh up`(이미지 캐시 포함) | 113 |
| 카탈로그 시드(100,000개) | 56 |
| 보조 시드(SKU, 투영) | 4 |
| `VACUUM ANALYZE` | 21 |
| arm 3회(warm 8 s + A 30 s + B 30 s, k6 기동 포함) | 81 |
| 전체 | 275 |

- load1 window 시작 6.25
- arm A 앞 10.02 → 뒤 9.55
- arm B 앞 9.26 → 뒤 8.73
- 같은 window의 다른 evidence 스택: 0건

### API 지연과 오류

| arm | rate/s | 요청 | 달성 rps | p50 ms | p95 ms | p99 ms | 오류% | write/s | sku upd | product upd | proj upd | dropped |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| A `search` | 25 | 751 | 25 | 13.5 | 78.3 | 146.1 | 0 | 0 | 0 | 0 | 0 | 0 |
| B `mix` | 25 | 751 | 25 | 11.7 | 67.7 | 117.1 | 0 | 25.0 | 375 | 375 | 361 | 0 |

- 빈 결과 응답: A 11 / B 11
- 64개 질의 중 한 질의가 이 카탈로그에서 0건을 돌려준 것으로 추정(질의당 약 12표본)
- 두 arm이 같은 질의 순환을 쓰므로 비교 조건은 동일
- write/s는 DB 델타를 30초로 나눈 값. 쓰기 psql은 `pg_sleep` 문장 실행 시간 때문에 30초보다 조금 길게 돌아 이 값은 상한
- `product_category_assignment` 델타는 두 arm 모두 0(이 하네스는 카테고리를 쓰지 않는다)

### 판정 기준별 결과

- F1 HTTP 이득 상한 ✓: A p95 78.3 ms < 130 ms(A2의 DB-only p95 129.6 ms). H1 반증 실패
- F2 쓰기 간섭 ✓: B p95 67.7 ms ≤ 1.5 × A 117.4 ms이고 차이 -10.6 ms(< 30 ms 조건도 미충족), B 오류율 0%
- F3 오류율 ✓: A 0% / B 0%
- F4 쓰기 유효성 ✓: 변경 750 unit(기대 750, sku 375 ,  product 375 ,  projection 361)
- F5 검색 부하 유효성 ✓: A 751/750, B 751/750, dropped 0
- F6 해석 불가(차이 15 ms 미만): p95 차이 -10.6 ms라 쓰기 간섭의 크기는 이 window에서 미해석

## 판단

**HTTP 검색 이득 잔존(H1 반증 실패). 동시 쓰기 25 unit/s에서 1.5배 상승 0건(H2 반증 실패). 차이 −10.6 ms는 F6 기준 미만이라 쓰기 간섭 크기 미해석.**

- B가 더 빨랐던 방향은 arm 순서, 워밍 효과와 혼재(한계)

## 사전 등록과 달라진 점

0건. 사전 등록한 arm, rate, window, 판정 기준 그대로 실행

## 용량 가정

- 프로필: `P2` / `S2` 등록; 실제 조건은 25 rps×30초, 카탈로그 10만, Colima VM 8 vCPU/12.9 GiB, 단일 실행
- 실제 노드: `P2`의 VM 10 vCPU / 읽기 5,000 RPS와 불일치; `P2` 5,000 RPS 예산을 이 25 rps 측정에 미적용
- 실측: A 검색 p95 78.3 ms / p99 146.1 ms, B 혼합(쓰기 25 unit/s) p95 67.7 ms / p99 117.1 ms; 오류 0%, dropped 0
- 산정: Little `C=λ×L`로 25×0.0783≈2.0 동시 요청; 같은 p95를 5,000 RPS에 대입하면 5,000×0.0783≈392 동시성(추정, 검증 전)
- 신뢰도: 측정 C급(1회, 750표본); 누락 가정: 반복 / ABBA 부재, F6 차이 −10.6 ms의 쓰기 간섭 크기 미해석
- 상세: [capacity-claim-register#exp-135](../02-decisions/capacity-claim-register.md#5-문서별-등록)

## 검증 상태

- 측정: arm A / B 각 751요청, 25 rps × 30초, 단일 호스트 1회(체크리스트 C급)
- 계산: Little `C = λ × L`로 25 × 0.0783 ≈ 2.0 동시 요청, 5,000 RPS 대입 392는 추정
- 가정: arm 순서 A→B 고정, B−A −10.6 ms는 순서 / 워밍 효과와 분리 불가
- 설계상 제외: 이름/카테고리 변경 쓰기(GIN / 투영 재작성), 앱 경유 쓰기 경로 — 공개 쓰기 경로 0건
- 설계상 제외: k6 컨테이너 CPU 샘플링 — 달성 rps와 `dropped` 0이 대체 근거
- 가정: 반복 / A/A 대조 0건으로 잡음 폭 미산정

## 한계

- arm 순서가 A → B로 고정이라 A가 JIT, 계획 워밍의 잔여 비용을 더 부담. B가 A보다 10.6 ms 빨랐던 원인은 이 순서 효과와 구분 불가(ABBA, A/A 대조 0건)
- 단일 호스트 1회, window당 750표본
- 이 문서의 절대 지연과 p99는 **체크리스트 기준 C급**(단일 호스트, 1회), 반복, A/A 대조로 잡음 폭은 측정 0건
- A/B 차이 15 ms 미만은 미해석
- 측정 window 30초, warm 8초
- `experiment-checklist.md` 권장 30~60초 warm, 60~120초 window보다 짧은 편
- JIT, 계획, 버퍼가 완전히 데워지지 않았을 가능성
- 쓰기는 앱 미경유(psql 한 세션). 검색 arm의 HTTP 경로는 그대로지만 쓰기 쪽 Tomcat/Hikari 경합은 누락
  - 25 unit/s × ~5 ms = 0.125 커넥션초/s → Hikari 풀 10의 1.25%(한 커넥션의 12.5%)
  - Tomcat 40스레드의 0.3%는 설정값 계산일 뿐 미실측
  - 이 누락은 B를 A 쪽으로 붙이는 방향
- 이름/카테고리 변경처럼 GIN과 투영을 갈아엎는 쓰기는 설계상 제외(공개 쓰기 경로 0건, 이름을 바꾸면 결과 집합이 달라진다). 검색 SQL의 이득이 줄어드는 가장 불리한 쓰기 유형은 이 하네스 범위 밖
- 쓰기 750 unit 중 상태 변경 375건이 상품 일부를 INACTIVE로 잔존(750 unit에서 25개, 0.025%). 검색 후보가 그만큼 줄어 B에 유리한 방향의 편향
- 결과 상품 대부분은 SKU가 1개(고정 120개, 쓰기풀 200개만 SKU 보유). 운영보다 `seller_sku` 조회가 가벼운 편
- 검색 `limit=5`는 EXP-126과 맞춘 값이고 운영 기본은 10(`ProductServiceImpl.java:46`). 운영은 직렬화와 SKU 조회가 조금 더 소요
- k6 컨테이너 CPU는 미샘플링. `dropped_iterations` 0과 달성 rps로 생성기가 목표 도착률을 지켰다는 것만 확인
- 앱 경로는 PgJDBC 서버 준비 문장(일반 계획) 사용. EXP-126 기준선은 커스텀 계획이므로 A p95 − 53.5 ms는 순수 앱 오버헤드가 아니라 계획 차이까지 포함
- 합성 카탈로그(EXP-123/126과 같은 고정 어휘 생성기). autovacuum 시점은 미통제, 쓰기 750 unit은 10만 행 테이블의 autovacuum 문턱(2만)에 미달

## 재현

1. `load-tests/evidence/stack.sh up <tag> <commit>`로 스택 기동(앱 이미지는 커밋별 캐시)
2. 같은 psql 세션에서 고정 입력과 규모 시드를 잇달아 실행: `atlas-application/src/test/resources/search/product-search-relevance.sql` + `load-tests/catalog-search/product-search-scale.sql`(`-v n=100000`), 이어서 `VACUUM ANALYZE product, product_channel_availability, seller_sku, product_listing_projection`.
3. 보조 시드: 고정 120 상품과 쓰기풀 200 상품에 SKU 1개씩, 채널 available 상품 전체에 `product_listing_projection` 행
4. 검색 부하는 `load-tests/catalog-search/mix.js`(이 PR)를 `-e QUERIES_JSON=<64개 질의>` `-e RATE=25 -e DURATION=30s -e LIMIT=5`로 세 번(warm 8 s, A, B) 실행
5. 쓰기 arm B는 같은 30초 동안 psql 한 세션에서 750 unit을 실행: 짝수 unit `UPDATE seller_sku SET price_won = ... WHERE seller_id = '<시드 셀러>' AND sku_id = 'mix-<i>'`, 홀수 unit `UPDATE product SET status = CASE WHEN status='ACTIVE' THEN 'INACTIVE' ELSE 'ACTIVE' END WHERE product_id = md5('catalog:'||i)::uuid`와 `UPDATE product_listing_projection SET status = (SELECT status FROM product WHERE product_id = ...), updated_at = now() WHERE product_id = ...`, 각 unit 뒤 `pg_sleep(1/25)`.
6. arm 앞뒤로 `SELECT pg_stat_force_next_flush()` 뒤 1초 대기하고 `pg_stat_user_tables`의 `seller_sku`/`product`/`product_listing_projection` `n_tup_upd+n_tup_ins+n_tup_del`을 읽어 델타 산출

구동 스크립트와 원자료 로그는 일회성이라 저장소 미보관(규칙 `experiment-artifacts.md`). 위 절차와 `mix.js`로 재현

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| HTTP 검색 p95는 이 window에서 78.3 ms였고 A2의 DB-only p95(129.6 ms) 미만 | arm A 751 요청, dropped 0, 오류 0%(같은 window) | 중간(체크리스트 C급, 단일 호스트 1회) |
| 동시 상품/SKU 변경(25 unit/s)은 이 window에서 검색 p95 1.5배 초과 상승 0건 | A 78.3 → B 67.7 ms(차이 -10.6 ms), 오류 0%, dropped 0 | 중간(체크리스트 C급, 1회, 15 ms 미만 차이 미해석) |
| 요청당 쿼리는 EXP-126이 잰 `searchPublic` 외에 2개 추가 | `findPage` `:319`, `sellerSkus` `:328` 추가 | 상(코드) |
| 동시 쓰기에서 이름 변경(GIN 갱신)의 영향은 이 하네스 범위 밖 | 쓰기 SQL에 이름 변경 없음, 공개 쓰기 경로 0건 | 상(범위) |

- 요청당 쿼리 근거: `ProductServiceImpl.java:290` → `:319` `findPage`, `:328` `sellerSkus`이고 응답 상위 5건 기준
