# EXP-036: keyword 검색 술어와 pg_trgm index

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**추적 이슈:** [#344](https://github.com/Neo1228/ATLAS/issues/344)

**상태:** Measured — 100k dataset에서 EXPLAIN(ANALYZE, BUFFERS) 비교

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 100k products |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | query plan only; no load |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 목적

- EXP-035의 읽기 부하에서 가장 느린 라우트: `needle` 검색
- 원인 후보 1: 키워드 조건의 **인덱스 불가 형태**로 정렬 순서 전체 행 스캔 여부
- 원인 후보 2: 100k 규모 자체의 정렬 비용 크기

## 기존 형태와 문제

```sql
AND (CAST(:keyword AS text) = '' OR position(CAST(:keyword AS text) in lower(p.name)) > 0)
```

- `position()` 단독: expression index 없이는 조건 사용 불가
- 플래너 동작: `product_listing_sort_idx` 정렬 순서 스캔, `Filter`로 매 행 검사, LIMIT 101행까지 정지 미발생
- 결과: 선택도가 낮은 키워드일수록 거의 전체 테이블 읽기

측정(100k 상품, warm cache):

```text
Limit (actual time=6.073..409.938 rows=10)
  -> Index Scan using product_listing_sort_idx on product p
        Filter: status='ACTIVE' AND POSITION('needle' IN lower(name)) > 0
        Rows Removed by Filter: 99990
        Buffers: shared hit=92826
Execution Time: 409.979 ms
```

- 10건 검색에 99,990행 폐기, shared buffer 92,826개 읽기

## 결정

- 조건을 **인덱스 가능한 형태**로 변경

```sql
   AND (CAST(:keyword AS text) = ''
       OR lower(p.name) LIKE '%' || replace(replace(replace(
               CAST(:keyword AS text), '\', '\\'), '%', '\%'), '_', '\_')
           || '%' ESCAPE '\')
```

- `LIKE`: `pg_trgm` GIN index 처리 경로
- 의미 동일 근거: 서비스의 키워드 trim, lowercase 선처리(`ProductServiceImpl`)
- `%`, `_`, `\`: 이스케이프로 **리터럴** 매칭 유지, 이전 `position()` 동작과 동일

- V43에서 `pg_trgm` 확장과 GIN index 추가

```sql
   CREATE EXTENSION IF NOT EXISTS pg_trgm;
   CREATE INDEX IF NOT EXISTS product_name_trgm_idx
       ON product USING gin (lower(name) gin_trgm_ops);
```

## 결과

### 선택도가 높은 키워드 (`needle`, 100k 중 10건)

| 항목 | 변경 전 | 변경 후 | 개선 배율 |
| --- | ---: | ---: | ---: |
| Execution Time | 409.979 ms | 8.725 ms | **47배** |
| Shared buffers | 92,826 | 554 | **168배** |
| Rows Removed by Filter | 99,990 | 0 | — |
| Plan | sort index 전체 스캔 | `Bitmap Index Scan on product_name_trgm_idx` | — |

### 선택도가 낮은 키워드 (`broad`, `catalog`)

- 조건: 거의 전 행 매칭

| 키워드 | Plan | Execution Time |
| --- | --- | ---: |
| broad | `Index Scan using product_listing_sort_idx` | 1.156 ms |
| catalog | `Index Scan using product_listing_sort_idx` | 1.055 ms |

- 플래너: trigram index 이득 없는 경우 기존 정렬 index 경로 선택
- **선택도에 따라 두 경로 모두 사용**, 나쁜 쪽 고정 미발생

## 회귀 검증

- 추가 테스트: `CatalogIntegrationTest.keywordSearchTreatsLikeWildcardsAsLiteralCharacters`
- `100%` 검색: `100 percent` 미매칭(=`%` 와일드카드 미적용)
- `size_42` 검색: `sizeX42` 미매칭(=`_` 와일드카드 미적용)
- `cotton` 일반 부분 문자열 검색: 기존 동작 유지

## 한계와 위험

- `CREATE EXTENSION`: 권한 요구
- 설치 불가 롤 환경: **DBA의 V43 이전 `pg_trgm` 설치** 필수
- 마이그레이션 주석: 이 조건 기록
- operator class: 확장 설치 스키마 소유
- Flyway target schema `search_path` 환경(테스트의 per-schema migration): unqualified `gin_trgm_ops`가 `operator class does not exist`로 실패
- V43: `pg_extension` 소유 스키마 조회로 동적 qualify
- 이 실패: 마이그레이션 통합 테스트가 실제 검출
- GIN index: 쓰기 비용과 저장 공간 증가
- 상품명 갱신 빈도 높은 워크로드: `fastupdate`, `gin_pending_list_limit` 별도 검토
- 현재 상품 생성/수정 빈도: 낮은 수준
- `LIKE '%…%'`: **앞쪽 와일드카드**로 trigram 최유리 형태
- 1–2글자 키워드: trigram 선택도 열악, index 이득 감소
- 해당 경우: 기존 정렬 index 경로 선택
- 실험 범위: EXPLAIN 수준 비교
- HTTP p95 개선: EXP-035 시나리오 재실행으로 확인

## 재현

```bash
# 1) 시드
docker compose -f compose.yaml -f 로컬 산출물/compose.capacity-node.yaml exec -T postgres \
  psql -U atlas -d atlas -v sellers=200 -v products_per_seller=500 \
  -f - < load-tests/seed-catalog-read.sql

# 2) 계획 비교 (변경 전 predicate는 position(...), 변경 후는 LIKE ... ESCAPE)
docker compose -f compose.yaml -f 로컬 산출물/compose.capacity-node.yaml exec -T postgres \
  psql -U atlas -d atlas -c "EXPLAIN (ANALYZE, BUFFERS) <listing query>"
```
