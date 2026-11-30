# EXP-140: pgvector 의미 검색을 기존 PostgreSQL과 10만 카탈로그에서 비용으로 재고, 품질은 임베딩 공급자 없이는 재지 못한다

- 상태: ◐ 사전 등록(측정 전). 결과와 판정은 측정 뒤 채운다.
- 날짜: 2026-11-30
- 관련: [#818](https://github.com/Neo1228/ATLAS/issues/818), [ADR-0126](../02-decisions/adr/ADR-0126-pgvector-semantic-search-rejection.md), D-216, [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md), [EXP-120](EXP-120-shopping-assistant-search-and-tool-safety.md), [EXP-123](EXP-123-product-search-candidate-pruning-at-scale.md), [EXP-126](EXP-126-product-search-common-gram-top-tier.md), [ADR-0053](../02-decisions/adr/ADR-0053-shared-infra-adoption-gates.md)

## 문제 한 문장

ADR-0109는 pgvector를 "`postgres:18.6` 이미지에 확장이 없고 상품·검색어마다 임베딩 모델 호출이 필요하다"는 이유로 기각했지만, 그 기각은 확장 가용성 확인과 구조 논증에 기대고 실제 저장·색인·질의 비용을 재지 않았다. 10만 상품과 한국어 라벨 64건이라는 같은 조건에서 pgvector의 비용을 재고, 의미 검색이 기존 n-gram 검색을 대체할 근거가 있는지 판정한다. 임베딩 공급자가 없으면 품질은 재지 못한다는 사실을 결과에 그대로 남긴다.

## 시나리오와 수치 가정

| 항목 | 값 | 근거 |
|---|---|---|
| 카탈로그 | 상품 100,120개(고정 입력 120 + 합성 100,000), 한국어 이름·설명 | EXP-123/EXP-126과 같은 생성기 |
| 검색 부하 | 피크 300 검색/초, 앱 인스턴스 3대, 플래시 세일 동시 구매자 50,000명 | 읽기 경로 1대당 100 rps를 p95 예산 안에서 처리한다는 가정 |
| 지연 예산 | 검색 API p95 200 ms | EXP-126 H3의 30만 개 목표와 같은 값 |
| 품질 기준선 | 라벨 64건 recall@5 0.956, nDCG@5 0.771 | EXP-120/EXP-123/EXP-126, `ProductSearchRelevanceIntegrationTest` |
| 벡터 | 384차원, 상품 1개당 1벡터 | 로컬·상용 임베딩 모델의 흔한 출력 차원. 모델은 정하지 않았다 |
| 비교 조건 | 같은 호스트, 같은 PostgreSQL 18 마이너스 이미지 계열, `shared_buffers=512MB`, `work_mem=16MB` | EXP-126과 같은 컨테이너 설정 |

## 사전 등록 가설과 반증 조건

| # | 가설 | 반증 조건 |
|---|---|---|
| H1 | 기존 `postgres:18.6` 이미지에는 pgvector가 없다 | `pg_available_extensions`에 `vector`가 1행 이상 있거나 `CREATE EXTENSION vector`가 성공 |
| H2 | 10만 × 384차원 벡터와 ANN 색인은 카탈로그 저장량을 유의미하게 늘린다(벡터 열 + 색인 ≥ 250 MB, 또는 기존 상품 테이블+검색 색인의 100% 이상) | 벡터 열 + 색인 합계 < 100 MB이거나 기존 대비 50% 미만 |
| H3 | HNSW/IVFFlat top-10 질의의 DB 시간 p95는 기존 n-gram 검색 p95(EXP-126 10만 S, 53.5 ms) 이하다 | 어느 ANN 색인이든 p95 > 53.5 ms |
| H4 | 가격·상태·채널 필터를 붙인 ANN은 필터 뒤 후보가 줄어 상위 10건의 유효 결과가 줄어든다 | 필터 조건에서도 상위 10건 중 유효 결과 10건이 유지되고, 필터 없는 ANN과 같은 비율 |
| H5 | 임베딩 공급자가 없으므로 라벨 64건의 의미 품질(recall@10·nDCG@10)은 잴 수 없다. 합성 난수 벡터로 계산한 관련도는 의미 품질의 근거가 아니다 | 저장소나 호스트에서 실제 임베딩 모델을 찾아 64건 질의·10만 상품 임베딩을 만들 수 있음 |

**채택 규칙(측정 전 고정):** 실제 임베딩으로 라벨 64건 품질이 기준선을 넘고, 임베딩 생성 + ANN + 필터를 포함한 종단 p95가 200 ms 이하이며, 저장·색인 비용이 정당화될 때만 API에 연결한다. 임베딩 공급자가 없으면 합성 벡터로 비용만 재고 API 연결 전에 멈춘다.

## 방법

1. `postgres:18.6` 컨테이너와 `pgvector/pgvector:pg18` 컨테이너를 각각 띄운다(둘 다 `atlasexp=ss` 라벨, 종료 시 `-v` 제거).
2. 두 컨테이너에 V1~V24 마이그레이션을 순서대로 적용하고, 고정 입력 `product-search-relevance.sql`과 `load-tests/catalog-search/product-search-scale.sql`(`n=100000`)로 같은 100,120행 카탈로그를 만든다. `VACUUM ANALYZE` 뒤 측정한다.
3. 기준선: `ProductRepository.searchPublic`의 현행 SQL을 `bench_variant`에 넣고 `bench_run`/`bench_report`로 라벨 64건 × 5바퀴를 잰다(EXP-123/EXP-126과 같은 하네스).
4. pgvector: 같은 100,120개 상품에 384차원 합성 단위 벡터를 붙인 `product_vector`를 만든다. 벡터는 `md5(product_id || 차원)`으로 만든 결정적 난수를 정규화한 것으로, 의미가 없다. 실측 항목:
   - `vector(384)` 열과 HNSW(`m=16`, `ef_construction=64`, cosine) 색인의 크기와 생성 시간
   - IVFFlat(`lists=100`, cosine) 색인의 크기와 생성 시간
   - top-10 질의 64건 × 5바퀴의 p50/p95(ef_search 40·100, probes 10)
   - 같은 질의의 exact scan 시간(비교용)
   - 색인 유무에 따른 1만 행 추가 삽입 시간
   - `status='ACTIVE'`·채널·가격 필터를 붙였을 때 상위 10건의 유효 결과 수
5. 모든 시간 측정은 `bash .omp/scripts/measure-lock.sh acquire ss 40`을 잡고 실행하며, 시작·끝 load1과 다른 라벨 스택 유무를 기록한다. load1 > 8이거나 다른 라벨 스택이 있으면 그 창은 오염으로 표시한다.
6. 품질: 임베딩 공급자를 먼저 찾는다(저장소 설정, 호스트의 로컬 모델). 없으면 합성 벡터로 관련도를 계산하지 않고 "품질 측정 불가"로 남긴다.

## 사전에 정한 한계

- 합성 난수 벡터는 실제 임베딩의 군집 구조가 없어 ANN 비용을 실제보다 불리하게(또는 다르게) 잴 수 있다. 이 실험의 지연·크기는 의미 품질의 근거가 아니다.
- 단일 호스트·단일 컨테이너 측정이라 3대·300 rps에서의 캐시·커넥션 풀 거동은 재지 않는다.
- 임베딩 모델의 한국어 품질, 호출 지연, 호출 비용은 공급자가 없어 재지 않는다.

## 결과

측정 뒤 채운다.
