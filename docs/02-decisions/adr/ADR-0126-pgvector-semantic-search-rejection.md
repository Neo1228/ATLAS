# ADR-0126: pgvector 의미 검색 미채택

- 상태: Accepted — 기각(비용은 측정, 의미 품질은 미측정)
- 날짜: 2026-11-30
- 관련:
  - [#818](https://github.com/Neo1228/ATLAS/issues/818)
  - [EXP-140](../../03-experiments/EXP-140-pgvector-semantic-search-cost-without-embedding-provider.md)
  - [ADR-0109](ADR-0109-shopping-assistant-and-ctype-independent-search.md)
  - [EXP-120](../../03-experiments/EXP-120-shopping-assistant-search-and-tool-safety.md)
  - [EXP-123](../../03-experiments/EXP-123-product-search-candidate-pruning-at-scale.md)
  - [EXP-126](../../03-experiments/EXP-126-product-search-common-gram-top-tier.md)
  - [ADR-0053](ADR-0053-shared-infra-adoption-gates.md), D-216

## 결정

**pgvector 기각.** 카탈로그 DB 2.9배(202 → 590 MB), 필터 ANN 평균 4.0행 반환, 임베딩 공급자 0건, 의미 품질 미측정

1. **pgvector 미채택.** `vector` 확장 / 벡터 열 / HNSW/IVFFlat 색인 / 관련 마이그레이션 / 검색 API 변경 0건. 이 결정으로 바뀌는 코드, 스키마, 설정은 0건
2. **기존 n-gram 검색 유지.** `ProductRepository.searchPublic`과 `ProductSearchRelevanceIntegrationTest`의 라벨 64건, recall@5 0.956, nDCG@5 0.771 기준선 유지
3. **아래 조건 전부 충족 시에만 재검토.**
   - 측정 가능한 임베딩 공급자 확정: 모델 / 차원 / 한국어 품질 근거 / 호출당 비용 / quota
   - 같은 라벨 64건에서 먼저 잰 n-gram의 recall@10, nDCG@10을 기준선으로 사용
   - 벡터 또는 하이브리드가 recall@10에서 기준선 이상, nDCG@10에서 기준선 초과
   - 상태, 채널, 가격 필터를 건 recall@10이 n-gram 이상
   - 임베딩 호출을 포함한 종단 p95가 3대, 300 rps에서 200 ms 이하
   - 카탈로그 DB 증가가 50% 이하이거나, 초과분의 저장, 운영 비용을 명시적 승인
4. 채택 시 n-gram 비대체, **하이브리드 후보** 유지
   - 장애 시 n-gram 롤백 수단 병행
   - 임베딩 모델과 차원, 재색인 절차 동시 기록

## 근거

### 문제

- ADR-0109는 pgvector를 "`postgres:18.6` 이미지에 확장이 없고 상품, 검색어마다 임베딩 모델 호출이 필요하다"는 구조 논증으로 기각
- 그러나 10만 상품에서 pgvector의 저장, 색인 생성, 질의, 필터 비용은 미측정
- 실제 임베딩이 있을 때 라벨 64건의 의미 품질이 기존 n-gram 검색(recall@5 0.956, nDCG@5 0.771)을 넘는지도 미측정
- 시나리오: 플래시 세일 동시 구매자 50,000명 / 앱 3대 / 검색 300 rps / p95 예산 200 ms

### 확인한 근거와 수치

| 근거 | 확인된 사실 | 이 결정에서 주장하지 않는 것 |
|---|---|---|
| 기존 이미지 | `postgres:18.6`에 `vector` 확장 0행, 생성 실패 | 확장을 이미지에 넣는 작업의 배포, 롤백 비용은 미측정 |
| 후보 이미지 | PostgreSQL **18.7**, pgvector **0.8.7** | 버전 차이가 검색 결과나 성능에 미치는 영향은 분리 측정 미실행 |
| EXP-140 저장 | 벡터 160 MB, HNSW 196 MB, 합계 355 MB, DB 590 MB(2.9배) | 실제 임베딩의 압축성, 분포를 반영하지 않은 크기. 합성 벡터 기준 |
| EXP-140 생성, 쓰기 | HNSW 36초/124초, IVFFlat 2.6초, 삽입 3.5 → 11.5초 | 운영 카탈로그 전체 재색인 시간과 배포 window은 미측정 |
| EXP-140 질의 | exact p50/p95 14.9/20.9, HNSW 0.1/0.3, n-gram 3.5/49.9 ms | 임베딩 호출 지연을 더한 종단 지연 아님 질의당 임베딩 호출 시간은 공급자가 없어 미측정 |
| EXP-140 필터 | ANN 평균 4.0행 반환, 정확 top-10과 3.9/10 겹침 | 실제 가격 분포, 카테고리 필터의 선택도는 미측정. 상품별 SKU 1행, 결정적 가격의 합성 분포 |
| 임베딩 공급자 | 모델, 엔드포인트 키 부재, `/embeddings` 401 | 상용 임베딩 API 사용 불가 단정 배제. 이 저장소와 호스트에 측정 가능한 공급자가 없다는 뜻 |
| 품질 | recall@10, nDCG@10 미계산, 색인 회수율 60/64 | 의미 검색이 n-gram보다 좋거나 나쁘다는 주장 배제 |
| ADR-0053 | 읽기 병목 없이 확장, 이미지, 외부 의존성 추가 근거 0건 | 앞으로도 병목 미발생 주장 배제 |

- 기존 이미지: `pg_available_extensions`에 `vector`가 0행이고 `CREATE EXTENSION vector`가 `extension "vector" is not available`로 실패
- 후보 이미지: `pgvector/pgvector:pg18`, 기존 18.6과 마이너 버전 차이
- EXP-140 저장: 10만 100,120 × 384차원, 카탈로그 DB는 202 MB에서 590 MB로 증가
- EXP-140 생성과 쓰기: 군집 36초 / 난수 124초(load1 9.91) / 삽입은 색인 없음 3.5초 / HNSW 11.5초(3.3배)
- EXP-140 질의: 깨끗한 window(load1 6.5~7.0)에서 top-10 기준, HNSW ef_search 40과 기존 n-gram top-5 비교
- EXP-140 필터: 상태/채널/가격 ≥ 9만원(통과율 11.0%) 필터에서 `LIMIT 10` 기준, `hnsw.iterative_scan='relaxed_order'`는 10행을 채우지만 p95가 0.9 → 2.6 ms로 증가
- 임베딩 공급자: `atlas-ai`에는 채팅 클라이언트만 존재, 호스트에 `OPENAI_API_KEY`가 없고 `OPENAI_BASE_URL`의 `/embeddings`는 401, 로컬 Ollama에는 `qwen2.5` 생성 모델뿐
- 품질: 사전 등록 지표 미계산, 합성 벡터 관련도 대체 미실행, ANN 회수율(ef_search 40) 60/64는 근사 오차일 뿐 의미 품질과 무관
- ADR-0053: 기존 n-gram은 10만 상품 p95 49.9 ms
- ADR-0053 한계: 앞으로의 병목 미발생 주장 배제

### 미해결 외부 입력

- 임베딩 공급자 선택에 필요한 입력:
  - 모델, 차원, 한국어 품질을 확인할 라벨
  - 호출당 비용과 quota, 데이터 반출 허용 여부
  - 장애 시 대체 경로
- 이미지 교체를 허용하려면 PostgreSQL 마이너 버전 변경(18.6 → 18.7)의 배포, 롤백 window과 검증 범위 확정
- 이 입력 전에는 pgvector 재측정 미실행

## 대안

| 대안 | 판단 |
|---|---|
| 지금 pgvector를 도입 | ✗ 기각. 이미지 교체, DB 2.9배, 색인 36~124초, 필터 starvation |
| n-gram 검색을 유지하고 동의어, 오타, 문턱을 개선 | ✓ 채택. 새 인프라, 외부 호출 없이 같은 라벨로 측정 가능 |
| 하이브리드(trigram + vector) | ✗ 지금은 기각. 품질 미측정 벡터의 비용과 필터 문제 동시 부담 |
| HNSW 대신 IVFFlat | ✗ 결정 불변. 질의 p95 6.5 ms로 HNSW보다 느림 |

- 지금 도입: 확장이 없는 이미지 교체, 품질 미측정
- n-gram 유지: ADR-0109의 재검토 조건(결과 없음 10% 초과)이 먼저
- 하이브리드: 공급자와 기준선이 생기면 후보
- IVFFlat: 생성 2.6초, 157 MB이고 확장, 이미지 교체, 품질 미측정 문제는 동일

| 합성 벡터로 품질을 대신 계산 | ✗ 기각. 의미 관련도의 근거 아님 이 실험은 합성 벡터를 비용 측정에만 사용 |

## 재검토 조건

결정 3의 조건 전부 충족 시에만. 요약:

- 임베딩 공급자 확정 → 같은 라벨 64건에서 n-gram recall@10, nDCG@10 기준선 선행 산출
- 필터를 건 recall@10이 n-gram 이상
- 종단 p95 200 ms 이하(3대, 300 rps)
- 카탈로그 DB 증가 50% 이하 또는 초과분 비용 승인

## 한계

- 벡터는 `md5` 기반 합성 난수와 1,000개 중심 + 잡음으로 생성. 실제 임베딩의 분포가 아니므로 저장 / 생성 / 질의 시간은 방향을 보는 값이고, 품질의 근거와 무관
- 단일 호스트 / 단일 컨테이너 / 라벨 64건. 3대 / 300 rps의 커넥션 풀 / 캐시 / 동시성 거동은 미측정
- HNSW 난수 벡터 생성(124초)과 IVFFlat 측정은 load1 > 8 window이라 상한 쪽 값. 나머지 질의, 삽입, 기준선은 load1 7 이하 window에서 측정
- 임베딩 모델의 한국어 품질, 호출 지연, 10만 상품 임베딩 생성 시간은 미측정
