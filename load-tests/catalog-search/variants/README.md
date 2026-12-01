# 검색 후보 축소 변형 SQL (EXP-123·EXP-126 이관본)

EXP-123과 EXP-126에서 비교한 `searchPublic` 변형 SQL과 측정 함수를 저장소로 옮긴 것이다.
**원본 이관, 이 PR에서 실행하지 않음.** 측정값, 원자료, 질의 fixture 생성 SQL은 커밋하지 않았다.

## 파일

| 파일 | 방식 | 실험 |
|---|---|---|
| `A0.sql` | #760 이전. `search_grams && q.grams`로 모든 검색어 n-gram을 가진 후보 | EXP-123, EXP-126 기준선 |
| `A1.sql` | `pg_stats.most_common_elem_freqs`로 가장 드문 `n − min_hits + 1`개 n-gram probe. `min_hits`를 별도 CTE 컬럼으로 두지 않고 술어 `hits * 5 >= query_size * 2`로 쓴 형태 | EXP-123 탐색 |
| `A1F.sql` | A1, A2와 같되 probe 빈도를 정확한 n-gram 빈도 테이블 `bench_gram_freq`에서 읽는다(V17 상한) | EXP-123 A1F |
| `A2.sql` | #760의 비둘기집 probe. `min_hits = (2n + 4) / 5`, `hits >= min_hits` | EXP-123, EXP-126 A2 |
| `B1000.sql` | A0 후보를 정렬 없이 1,000행에서 자름 | EXP-123 B1000(기각) |
| `S.sql` | 현재 `ProductRepository.searchPublic`. 단계 1(`search_grams @> q.grams`) → 필요할 때만 단계 2(A2 probe) | EXP-126 S(채택) |
| `bench.sql` | `bench_variant`, `bench_result`, `bench_top` 테이블, 명명 매개변수를 `$1..$5`로 바꾸는 `bench_sql`, 후보 수를 세는 `bench_candidates`, `EXPLAIN (ANALYZE, BUFFERS)`를 도는 `bench_run` | EXP-123, EXP-126 측정 함수 |

`S.sql`은 손으로 고치지 않고 저장소의 현재 질의에서 뽑는다.

```bash
python3 load-tests/catalog-search/variants/extract-S.py > load-tests/catalog-search/variants/S.sql
```

`extract-S.py`는 `ProductRepository.searchPublic`의 `@Query` 텍스트 블록을 그대로 떼어내고 들여쓰기만
벗긴다. `ATLAS_REPO`로 저장소 루트를 바꿀 수 있다.

## 측정 준비

- 카탈로그 생성기: [`../product-search-scale.sql`](../product-search-scale.sql)(EXP-123과 같은 생성기)
- `bench.sql`은 `bench_query` 테이블을 읽고, `A1F.sql`은 `bench_gram_freq`를 읽는다. 원본 실험의
  `fixture-load.sql`(`bench_query`, `search_fixture_query`, `bench_gram_freq` 생성)은 이 이관에 포함하지 않았다.
- 변형 SQL은 명명 매개변수(`:query`, `:minPriceWon`, `:maxPriceWon`, `:asOf`, `:limit`)를 쓴다. `bench.sql`의
  `bench_sql(v)`가 이를 `$1..$5`로 바꾸므로, 먼저 `bench_variant`에 변형을 등록해야 한다. 원본 실험은
  `variants.sql` 한 파일에서 `INSERT INTO bench_variant VALUES ('A0', $s$...$s$)`로 등록했고 그 파일은 이 이관
  범위가 아니다. **이 PR은 등록 스크립트를 만들지 않았고 측정도 실행하지 않았다.**
- 등록 뒤 `SELECT bench_run('<tag>', 'S', 5);`가 질의마다 상위 5건과 `EXPLAIN (ANALYZE, BUFFERS)` 결과를
  `bench_result`, `bench_top`에 남긴다.

## 원자료

EXP-126의 320표본, 플랜 원자료와 EXP-123의 측정 로그는 저장소에 없다. `bench.sql`과 변형 SQL이 있으므로 같은
DB, 같은 질의 fixture에서 다시 잴 수는 있지만, 문서의 수치를 그대로 재계산할 수는 없다.
