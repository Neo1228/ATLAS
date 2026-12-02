# 검색 후보 축소 변형 SQL (EXP-123·EXP-126 이관본)

- EXP-123과 EXP-126에서 비교한 `searchPublic` 변형 SQL과 측정 함수의 저장소 이관
- **원본 이관, 이 PR에서 실행 0**
- 측정값, 원자료, 질의 fixture 생성 SQL 미커밋

## 파일

| 파일 | 방식 | 실험 |
|---|---|---|
| `A0.sql` | #760 이전. `search_grams && q.grams`로 모든 검색어 n-gram을 가진 후보 | EXP-123, EXP-126 기준선 |
| `A1.sql` | `pg_stats.most_common_elem_freqs`로 가장 드문 `n − min_hits + 1`개 n-gram probe. `min_hits`를 별도 CTE 컬럼으로 두지 않고 술어 `hits * 5 >= query_size * 2`로 쓴 형태 | EXP-123 탐색 |
| `A1F.sql` | A1, A2와 같되 probe 빈도를 정확한 n-gram 빈도 테이블 `bench_gram_freq`에서 읽는 형태(V17 상한) | EXP-123 A1F |
| `A2.sql` | #760의 비둘기집 probe. `min_hits = (2n + 4) / 5`, `hits >= min_hits` | EXP-123, EXP-126 A2 |
| `B1000.sql` | A0 후보를 정렬 없이 1,000행에서 자름 | EXP-123 B1000(기각) |
| `S.sql` | 현재 `ProductRepository.searchPublic`. 단계 1(`search_grams @> q.grams`) → 필요할 때만 단계 2(A2 probe) | EXP-126 S(채택) |
| `bench.sql` | `bench_variant`, `bench_result`, `bench_top` 테이블, 명명 매개변수를 `$1..$5`로 바꾸는 `bench_sql`, 후보 수를 세는 `bench_candidates`, `EXPLAIN (ANALYZE, BUFFERS)`를 도는 `bench_run` | EXP-123, EXP-126 측정 함수 |

`S.sql`은 수동 수정 없이 저장소의 현재 질의에서 추출

```bash
python3 load-tests/catalog-search/variants/extract-S.py > load-tests/catalog-search/variants/S.sql
```

`extract-S.py`는 `ProductRepository.searchPublic`의 `@Query` 텍스트 블록을 그대로 떼어내고 들여쓰기만 제거

`ATLAS_REPO`로 저장소 루트 지정

## 측정 준비

- 카탈로그 생성기: [`../product-search-scale.sql`](../product-search-scale.sql)(EXP-123과 같은 생성기)
- `bench.sql`의 `bench_query` 테이블 참조, `A1F.sql`의 `bench_gram_freq` 참조
- 원본 실험의 `fixture-load.sql`(`bench_query`, `search_fixture_query`, `bench_gram_freq` 생성)은 이 이관 범위 밖
- 변형 SQL의 명명 매개변수: `:query`/`:minPriceWon`/`:maxPriceWon`/`:asOf`/`:limit`
- `bench.sql`의 `bench_sql(v)`가 이를 `$1..$5`로 변환하므로 `bench_variant`에 변형 사전 등록 필수
- 원본 실험의 `variants.sql` 단일 파일 등록(`INSERT INTO bench_variant VALUES ('A0', $s$...$s$)`) — 해당 파일은 이 이관 범위 밖
- **이 PR은 등록 스크립트 미생성, 측정 실행 0**
- 등록 뒤 `SELECT bench_run('<tag>', 'S', 5);`가 질의마다 상위 5건과 `EXPLAIN (ANALYZE, BUFFERS)` 결과를 `bench_result`, `bench_top`에 기록

## 원자료

- EXP-126의 320표본, 플랜 원자료와 EXP-123의 측정 로그는 저장소 미보관
- `bench.sql`과 변형 SQL로 같은 DB, 같은 질의 fixture 재측정 경로
- 문서 수치의 그대로 재계산 불가
