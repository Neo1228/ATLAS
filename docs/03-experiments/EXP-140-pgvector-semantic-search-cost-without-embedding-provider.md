# EXP-140: pgvector 비용 측정, 품질 불가

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `300 search/s assumed`, VU `VU 미해당: assumed 300/s, no load`, S/P `-`

- 상태: ✓ 완료, pgvector 비용 측정 완료
- 임베딩 공급자 부재로 의미 품질은 `운영 게이트`(공급자·자격 확보가 차단 조건)
- 미채택
- 날짜: 2026-11-30
- 관련:
  - [#818](https://github.com/Neo1228/ATLAS/issues/818)
  - [ADR-0126](../02-decisions/adr/ADR-0126-pgvector-semantic-search-rejection.md), [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md)
  - [EXP-120](EXP-120-shopping-assistant-search-and-tool-safety.md), [EXP-123](EXP-123-product-search-candidate-pruning-at-scale.md)
  - [EXP-126](EXP-126-product-search-common-gram-top-tier.md), [ADR-0053](../02-decisions/adr/ADR-0053-shared-infra-adoption-gates.md), D-216

## 검증 상태

- `측정`: 저장 202 → 590 MB, HNSW 생성 36/124초, IVFFlat 2.6초, 삽입 3.5 → 11.5초, 질의 p50/p95, 필터 ANN 평균 4.0행(단일 호스트)
- `계산`: 590 ÷ 202 = 2.92배, 355 MB = 벡터 160 + HNSW 196, 색인 회수율 60/64 / 62/64
- `가정`: 필터 선택도 11.0%는 상품별 SKU 1행 / 결정적 가격의 합성 분포 기준
- `운영 게이트`: recall@10, nDCG@10, 질의당 임베딩 지연, 한국어 품질; 임베딩 공급자 확정 전 차단
- `설계상 제외`: 3대/300 rps 커넥션 풀 / 캐시 거동, 하이브리드 질의 생성
- `추가 검증`: 공급자 확보 후 같은 라벨 64건 재측정, EXP-140과 issue #818

**결론: DB 202 → 590 MB(2.9배), HNSW 생성 36~124초, 가격 11% 필터 ANN 상위 10건 중 4.0건; 공급자 0건으로 recall@10, nDCG@10은 `운영 게이트`; pgvector 미채택.**

## 문제

- ADR-0109는 pgvector를 "`postgres:18.6` 이미지에 확장이 없고 상품, 검색어마다 임베딩 모델 호출이 필요하다"는 이유로 기각. 다만 그 기각은 확장 가용성 확인과 구조 논증에 의존하고 실제 저장, 색인, 질의 비용은 측정 0건
- 10만 상품과 한국어 라벨 64건이라는 같은 조건에서 pgvector의 비용을 재고, 의미 검색이 기존 n-gram 검색을 대체할 근거 유무를 판정
- 임베딩 공급자가 없으면 품질을 재지 못한다는 사실을 결과에 그대로 기록

## 측정 조건

### 시나리오와 수치 가정

| 항목 | 값 | 근거 |
|---|---|---|
| 카탈로그 | 상품 100,120개(고정 입력 120 + 합성 100,000), 한국어 이름, 설명 | EXP-123/EXP-126과 같은 생성기 |
| 검색 부하 | 피크 300 검색/초, 앱 인스턴스 3대, 플래시 세일 동시 구매자 50,000명 | 읽기 경로 1대당 100 rps를 p95 예산 안에서 처리한다는 가정 |
| 지연 예산 | 검색 API p95 200 ms | EXP-126 H3의 30만 개 목표와 같은 값 |
| 품질 기준선 | 라벨 64건 recall@5 0.956, nDCG@5 0.771 | EXP-120/123/126 기준선 |
| 벡터 | 384차원, 상품 1개당 1벡터 | 로컬, 상용 임베딩 모델의 흔한 출력 차원. 모델은 미정 |
| 비교 조건 | PostgreSQL 18, `shared_buffers=512MB`, `work_mem=16MB` | EXP-126과 같은 컨테이너 설정 |

- 품질 기준선 상세: `ProductSearchRelevanceIntegrationTest`

### 사전 등록 가설과 반증 조건

| # | 가설 | 반증 조건 |
|---|---|---|
| H1 | 기존 `postgres:18.6` 이미지에는 pgvector 부재 | `vector` 1행 이상 또는 `CREATE EXTENSION` 성공 |
| H2 | 10만 × 384차원 벡터 + ANN 색인은 저장량 250 MB 이상 증가 | 벡터 열 + 색인 합계 < 100 MB이거나 기존 대비 50% 미만 |
| H3 | ANN top-10 DB p95는 n-gram p95(EXP-126, 53.5 ms) 이하 | 어느 ANN 색인이든 p95 > 53.5 ms |
| H4 | 가격, 상태, 채널 필터를 붙인 ANN은 필터 뒤 후보가 줄어 상위 10건의 유효 결과 감소 | 필터 조건에서도 상위 10건 중 유효 결과 10건이 유지되고, 필터 없는 ANN과 같은 비율 |
| H5 | 라벨 64건 recall@10, nDCG@10 측정 불가, 합성 벡터는 품질 근거 무관 | 저장소나 호스트에서 실제 임베딩 모델을 찾아 64건 질의, 10만 상품 임베딩 생성 가능 |

- H1 판정 근거: `pg_available_extensions`
- H2 조건 상세: 기존 상품 테이블+검색 색인의 100% 이상
- H5 상세: 임베딩 공급자가 없고 합성 난수 벡터 관련도는 의미 품질 근거와 무관

#### 채택 규칙 (측정 전 고정)

- 실제 임베딩으로 라벨 64건 품질의 기준선 통과
- 임베딩 생성 + ANN + 필터를 포함한 종단 p95가 200 ms 이하
- 저장, 색인 비용이 정당화될 때만 API에 연결
- 임베딩 공급자가 없으면 합성 벡터로 비용만 재고 API 연결 전에 중단

### 방법

1. `postgres:18.6` 컨테이너와 `pgvector/pgvector:pg18` 컨테이너를 각각 기동(둘 다 `atlasexp=ss` 라벨, 종료 시 `-v` 제거)
2. 두 컨테이너에 V1~V24 마이그레이션을 순서대로 적용하고, 고정 입력 `product-search-relevance.sql`과 `load-tests/catalog-search/product-search-scale.sql`(`n=100000`)로 같은 100,120행 카탈로그를 생성한 뒤 `VACUUM ANALYZE`로 측정
3. 기준선: `ProductRepository.searchPublic`의 현행 SQL을 `bench_variant`에 넣고 `bench_run`/`bench_report`로 라벨 64건 × 5바퀴 측정(EXP-123/EXP-126과 같은 하네스)
4. pgvector: 같은 100,120개 상품에 384차원 합성 단위 벡터를 붙인 `product_vector` 생성. 벡터는 `md5(product_id || 차원)`으로 만든 결정적 난수를 정규화한 것으로, 의미 0건. 실측 항목:
   - `vector(384)` 열과 HNSW(`m=16`, `ef_construction=64`, cosine) 색인의 크기와 생성 시간
   - IVFFlat(`lists=100`, cosine) 색인의 크기와 생성 시간
   - top-10 질의 64건 × 5바퀴의 p50/p95(ef_search 40, 100, probes 10)
   - 같은 질의의 exact scan 시간(비교용)
   - 색인 유무에 따른 1만 행 추가 삽입 시간
   - `status='ACTIVE'`, 채널, 가격 필터를 붙였을 때 상위 10건의 유효 결과 수
5. 모든 시간 측정은 `bash .omp/scripts/measure-lock.sh acquire ss 40`을 잡고 실행하며, 시작, 끝 load1과 다른 라벨 스택 유무를 기록. load1 > 8이거나 다른 라벨 스택이 있으면 그 window은 오염으로 표시
6. 품질: 임베딩 공급자를 먼저 탐색(저장소 설정, 호스트의 로컬 모델). 없으면 합성 벡터로 관련도를 계산하지 않고 "품질 측정 불가"로 기록

### 측정 환경

| 항목 | 기존 | pgvector |
|---|---|---|
| 이미지 | `postgres:18.6` | `pgvector/pgvector:pg18` |
| 서버 | PostgreSQL 18.6 | PostgreSQL 18.7, pgvector 0.8.7 |
| 설정 | `shared_buffers=512MB`, `work_mem=16MB`, 나머지 기본값 | 동일 |
| 데이터 | V1~V24 적용, 고정 입력 120 + 합성 100,000 = 100,120행 | 동일 |
| 벡터 | 미적용 | `product_vector` 100,120행 × 384차원 |
| 검색 기준선 | `ProductRepository.searchPublic` 현행 SQL | 동일(비교용으로 넣지 않음) |

- 벡터는 `md5(product_id || ':' || 차원)`으로 만든 결정적 난수를 384차원으로 묶은 **합성 벡터**. 의미, 군집 구조 0건
- 질의 벡터도 처음에는 같은 방식의 난수
- ANN 색인 회수율을 해석 가능하게 하려고 1,000개 중심 + 0.35 잡음으로 만든 상품 벡터와 같은 분포(중심 + 0.20 잡음)로 재생성
- 두 분포 모두 실제 임베딩이 아니므로 **의미 품질 근거와 무관.**

측정 window(호스트 load1, 코어 11개):

| 측정 | 시각 | load1 시작 → 끝 | 판정 |
|---|---|---|---|
| 기준선 n-gram 64×5 | 23:08:14~23:08:21 | 6.51 → 7.01 | 깨끗 |
| exact 순차 검색, HNSW 질의(군집 벡터) | 23:08:50~23:08:56 | 6.73 → 6.59 | 깨끗 |
| 필터 ANN, iterative scan | 23:09:06~23:09:15 | 6.91 → 6.94 | 깨끗 |
| 1만 벡터 삽입(색인 유/무) | 23:09:43~23:09:58 | 7.04 → 6.68 | 깨끗 |
| HNSW 생성(군집 벡터) | 23:04:48~23:05:24 | 6.56 → 7.75 | 깨끗 |
| HNSW 생성(난수 벡터) | 23:00:35~23:02:39 | 6.84 → 9.91 | **오염(끝 load1 > 8)** |
| IVFFlat 생성, 질의 | 23:03:51~23:03:56 | 8.22 → 8.20 | **오염** |
| 기준선 최초 측정 | 22:55:55~22:56:01 | 8.78 → 8.64 | **오염** |

## 결과

### 확장 가용성(H1)

기존 이미지에서 `SELECT count(*) FROM pg_available_extensions WHERE name='vector'`는 **0행**이고 `CREATE EXTENSION vector`는 `ERROR: extension "vector" is not available`로 실패. pgvector 이미지에는 0.8.7이 있었고 `CREATE EXTENSION`이 성공. 기존 이미지를 쓰려면 이미지 교체가 필요(서버 마이너 버전도 18.6 → 18.7로 변경)

### 저장, 생성, 질의 비용(H2, H3)

| 항목 | 값 | 조건 |
|---|---|---|
| `product_vector` 테이블 | **160 MB** | 100,120 × 384차원, 색인 제외 |
| HNSW 색인 | **196 MB**, 생성 **36초**(군집) / **124초**(난수) | `m=16`, `ef_construction=64`, cosine |
| IVFFlat 색인 | **157 MB**, 생성 **2.6초** | `lists=100`, cosine, 오염 window |
| 벡터 테이블 + HNSW 합계 | **355 MB** | `pg_total_relation_size` |
| 데이터베이스 전체 | **590 MB** (기존 202 MB, **2.9배**) | 카탈로그는 동일 |
| 1만 벡터 삽입 | **11.5초**(색인 있음) vs **3.5초**(색인 없음), **3.3배** | HNSW 유지 비용 포함 |
| exact top-10, 64×5 | p50 **14.9 ms**, p95 **20.9 ms** | 색인 끔, 군집 벡터 |
| HNSW top-10, ef_search 40 | p50 **0.1 ms**, p95 **0.3 ms** | 군집 벡터, 깨끗한 window |
| HNSW top-10, ef_search 100 | p50 **0.2 ms**, p95 **0.4 ms** | 군집 벡터, 깨끗한 window |
| HNSW top-10, ef_search 40 | p50 2.0 ms, p95 5.3 ms | 난수 벡터, 오염 window |
| IVFFlat top-10, probes 10 | p50 2.9 ms, p95 6.5 ms | 난수 벡터, 오염 window |
| 기존 n-gram top-5, 64×5 | p50 **3.5 ms**, p95 **49.9 ms** | 깨끗한 window, 상위 5건 64/64 동일 |

HNSW의 색인 자체 회수율(정확한 top-10 대비)은 군집 벡터에서 ef_search 40 **60/64**, ef_search 100 **62/64**. 이는 색인 근사 오차일 뿐 의미 관련도와 무관

### 필터가 붙은 ANN(H4)

상품 검색은 상태, 판매 채널, 가격 조건을 함께 적용. pgvector는 색인으로 후보를 고른 뒤 필터를 적용하므로, 선택도가 낮은 필터에서는 `LIMIT 10` 충족 불가

| 질의 | 반환 행 평균 | p50 ms | p95 ms | 정확한 필터 top-10과 중복 |
|---|---|---|---|---|
| 상태, 채널(통과율 약 96%) | 10.0 | 0.1 | 0.4 | - |
| 상태, 채널, 가격 ≥ 9만원(통과율 약 11%) | **4.0** | 0.4 | 0.9 | 평균 **3.9/10** |
| 같은 가격 필터 + `hnsw.iterative_scan='relaxed_order'` | 10.0 | 1.3 | 2.6 | - |

- 가격 필터: `seller_sku` 1행/상품 및 10,000~100,000원 결정적 가격. 11,058개(11.0%)가 9만원 이상
- 필터를 그대로 두면 상위 10건을 채우려면 `ef_search`를 약 10/0.11 ≈ 91 이상으로 올리거나 iterative scan을 켜야 하고, 그만큼 지연이 증가

### 품질(H5)

의미 품질 지표는 라벨 64건의 **recall@10과 nDCG@10**(relevant=2, partial=1)으로 사전 등록. 임베딩 공급자가 없어 값 계산 불가

- 저장소 설정에 임베딩 모델, 엔드포인트 키 0건. `atlas-ai`는 채팅 클라이언트(`OpenAiChatClient`)뿐
- 호스트에 `OPENAI_API_KEY`가 없고, `OPENAI_BASE_URL`(로컬 8787)의 `/embeddings`는 `401 invalid_api_key`를 반환
- 로컬 Ollama에는 `qwen2.5` 생성 모델만 있고 임베딩 모델 0건

따라서 합성 벡터로 관련도를 계산하지 않았고, 의미 품질 값은 **0건**. 기존 n-gram 기준선은 recall@5 0.956, nDCG@5 0.771이고, 10만 상품 임베딩 생성 비용과 질의당 임베딩 지연도 `운영 게이트`(공급자 부재)

### 가설 판정

| # | 판정 | 근거 |
|---|---|---|
| H1 기존 이미지에 pgvector 부재 | **성립** | `pg_available_extensions` 0행, `CREATE EXTENSION` 실패 |
| H2 저장량 ≥ 250 MB 또는 기존 대비 100% 이상 | **성립** | 벡터+HNSW 355 MB, DB 202 → 590 MB(2.9배) |
| H3 ANN DB 시간 p95 ≤ 53.5 ms | **성립(단, DB 시간만)** | HNSW p95 0.3~5.3 ms, IVFFlat 6.5 ms. 임베딩 호출은 제외 |
| H4 필터 ANN의 유효 결과 감소 | **성립** | 가격 11% 필터에서 10건 중 4.0건, 정확한 top-10과 3.9/10 중복 |
| H5 임베딩 없이는 의미 품질 측정 불가 | **성립** | 공급자, 키, 모델 0건, 합성 벡터로 미대체 |

## 판단

**pgvector 미채택(보류). 사전 채택 규칙의 세 조건 중 의미 품질과 종단 지연은 `운영 게이트`, 비용은 기준선 초과.**

1. 기존 `postgres:18.6` 이미지에 확장이 없어 이미지 교체가 필요하고, 서버 마이너 버전도 변경
2. 임베딩 공급자가 없어 recall@10, nDCG@10은 `운영 게이트`. 기존 n-gram은 라벨 64건 recall@5 0.956, nDCG@5 0.771이고 10만 상품 p95 49.9 ms. 품질 근거 없는 대체 불가
3. 저장은 DB 202 → 590 MB(2.9배), HNSW 생성 36~124초, 1만 벡터 삽입 3.3배이고 이 비용을 정당화할 측정된 병목 0건
4. 필터 ANN은 11% 선택도에서 상위 10건 중 4건만 반환
   - 실제 검색은 상태, 채널, 가격 필터를 항상 걸므로 iterative scan이나 ef_search 상향
   - 그 비용과 정확도 trade-off는 별도 측정
5. ANN의 DB 시간 이득(3.5 ms → 0.1 ms)은 질의당 임베딩 호출이 더해지면 소멸 가능하고, 그 호출 지연은 `운영 게이트`(공급자 지연·quota 미확보)

- ADR-0053의 "측정된 병목에만 인프라를 추가한다" 기준도 미충족
  - 색인을 추가해도 남는 병목이 측정되지 않았고, 임베딩 공급자라는 새 외부 의존성, 비용, 장애 지점 발생
  - ADR-0109의 재검토 조건(검색 로그의 결과 없음 10% 초과 또는 동의어 실패 반복)과 임베딩 공급자 확보가 함께 충족될 때 같은 라벨로 재측정

### 하이브리드(trigram + vector)를 재지 않은 이유

- 사전 채택 규칙은 "품질이 기준선을 넘고 종단 지연이 예산 안"일 때만 구현, 비교를 허용
- 벡터 경로의 의미 품질을 재지 못했으므로 하이브리드의 관련도 이득도 측정 불가
- 비용은 이미 잰 두 경로와 질의당 임베딩 호출의 합 이상:
  - 기존 n-gram p50 3.5 ms, p95 49.9 ms
  - HNSW DB p95 0.3 ms + 필터 시 2.6 ms
- 따라서 하이브리드 질의 미생성, API 연결 0건

## 한계

- 합성 난수 벡터는 실제 임베딩의 군집 구조가 없어 ANN 비용을 실제보다 불리하게(또는 다르게) 측정 가능성. 이 실험의 지연, 크기는 의미 품질 근거와 무관
- 단일 호스트, 단일 컨테이너 측정이라 3대, 300 rps에서의 캐시, 커넥션 풀 거동은 `설계상 제외`(단일 컨테이너 측정 범위)
- 임베딩 모델의 한국어 품질, 호출 지연, 호출 비용은 공급자가 없어 `운영 게이트`

- 합성 난수와 군집 벡터는 실제 임베딩의 분포와 무관. 색인 크기 / 생성 시간 / 질의 시간은 방향을 보는 값이고, 의미 품질 근거와 무관
- 단일 호스트 / 단일 컨테이너 / 64개 질의. 3대 / 300 rps에서의 커넥션 풀 / 캐시 거동은 `설계상 제외`(단일 호스트 측정 범위)
- HNSW 난수 벡터 생성(124초)과 IVFFlat 측정은 load1 > 8 window이라 상한 쪽 값. 군집 벡터 HNSW 생성(36초)과 질의, 삽입은 깨끗한 window
- 임베딩 모델의 한국어 품질, 호출 지연, 호출 비용, 10만 상품 임베딩 생성 시간은 공급자가 없어 `운영 게이트`
- ANN 색인 회수율 60/64, 62/64는 합성 군집 데이터의 근사 오차이고, 의미 관련도와 무관

## 재현

1. 두 컨테이너를 기동: `docker run -d --name pg18 -e POSTGRES_PASSWORD=... -p 55432:5432 postgres:18.6 -c shared_buffers=512MB -c work_mem=16MB`, 같은 명령으로 `pgvector/pgvector:pg18`을 55433에
2. V1~V24를 순서대로 적용한 뒤 고정 입력과 생성기를 한 세션에서 실행: `psql -v n=100000 -f atlas-application/src/test/resources/search/product-search-relevance.sql -f load-tests/catalog-search/product-search-scale.sql`, 이어서 `VACUUM ANALYZE product; VACUUM ANALYZE product_channel_availability;`.
3. 기준선은 `bench_variant`에 `searchPublic` 문자열을 넣고 `bench_run`/`bench_report`(EXP-123 하네스)로 64건 × 5바퀴
4. 벡터는 `product_vector(product_id uuid PRIMARY KEY, embedding vector(384))`에 `md5(product_id || ':' || g)` 난수 384개를 넣어 생성하고, HNSW는 `CREATE INDEX ... USING hnsw (embedding vector_cosine_ops) WITH (m=16, ef_construction=64)`, IVFFlat은 `lists=100`.
5. 질의 64개는 `bench_vec`에 넣고 `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)`을 5바퀴 돌려 `Execution Time`을 수집. 정확한 top-10은 `enable_indexscan=off`, `enable_bitmapscan=off`로 같은 질의를 돌려 비교
6. 필터는 `product.status='ACTIVE'`, `product_channel_availability`의 `ONLINE_STORE` 가용, `seller_sku.price_won >= 90000`을 사용하고 가격은 상품별 1행 `10000 + abs(hashtext(product_id::text)) % 90001`원

측정에 쓴 일회성 스크립트와 원자료는 저장소 미업로드. 위 SQL로 같은 표 재생성
