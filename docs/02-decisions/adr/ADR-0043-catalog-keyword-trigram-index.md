# ADR-0043: Catalog keyword trigram index

- 상태: Accepted(구현 완료)
- 날짜: 2026-11-18
- 추적: [Issue #344](https://github.com/Neo1228/ATLAS/issues/344)

## 맥락

- `GET /api/products`의 키워드 필터 조건

```sql
AND (CAST(:keyword AS text) = '' OR position(CAST(:keyword AS text) in lower(p.name)) > 0)
```

- `position()`의 index 미표현, 플래너의 `product_listing_sort_idx` 정렬 순서 훑기, 매 행 `Filter` 검사
- LIMIT 충족까지 미정지
- EXP-036 100k 상품, `needle`(10건 매칭) 기준 측정
- 결과: 409.979 ms와 shared hit 92,826, 99,990행 탈락
- EXP-035 읽기 부하 최고 지연 라우트 원인
- EXP-028/ADR-0040 정렬, cursor 경로 최적화 완료
- 남은 병목은 정렬 아닌 조건의 형태

## 결정

1. 조건을 `lower(p.name) LIKE '%' || escaped(keyword) || '%' ESCAPE '\'` 변경
2. `V1__baseline.sql`의 `pg_trgm` 확장과 `product_name_trgm_idx` GIN index(구 V43 migration은 baseline에 squash)
3. `%`, `_`, `\` 이스케이프, 이전과 동일 리터럴 매칭

## 근거

- `LIKE '%…%'`의 trigram GIN index 대표 형태. 앞쪽 와일드카드 trigram 유리, 뒤쪽 와일드카드 부분 문자열 검색 동작
- 서비스의 키워드 trim, lowercase 선행(`ProductServiceImpl.listProductsPageInternal`), `lower(p.name)` 조합 시 대소문자 의미 불변
- 선택도 낮은 키워드(`broad`, `catalog`) 플래너의 기존 정렬 index 선택(1.1 ms), 한쪽 고정 아님
- 측정(100k, warm cache):

| 키워드 | 변경 전 | 변경 후 |
| --- | ---: | ---: |
| `needle` (10건) | 409.979 ms / 92,826 hits | 8.725 ms / 554 hits |
| `broad` (거의 전 행) | — | 1.156 ms (기존 정렬 index) |

## 기각한 대안

| 대안 | 기각 이유 |
| --- | --- |
| `to_tsvector` 전문 검색 + GIN | 단어 단위, `size_42`/`100%` 동작 변경, 형태소 분석 필요 |
| `lower(name)` B-tree prefix index | 앞쪽 와일드카드 검색 미지원 |
| 애플리케이션 메모리 캐시 | 100k×2 SKU 보유, 무효화/메모리 비용 과다, DB 문제 우회 |
| 그대로 두고 DB만 확장 | 쿼리 형태 원인, 자원 증설 접근, EXP-035 DB 병목 확인 |
| 별도 검색 엔진 도입 | 운영 비용, 동기화 실패 모드 과다, 현재 규모 정당화 부재 |

## 결과와 한계

- **권한**: `CREATE EXTENSION` 권한 요건
  - 관리형 PostgreSQL 애플리케이션 롤 불가 시 DBA의 baseline 적용 전 `pg_trgm` 설치
- **operator class 스키마**: `gin_trgm_ops`의 확장 소유 스키마 소속
  - Flyway target schema `search_path` 설정 시 unqualified 이름 해석 불가
  - baseline migration의 `pg_extension`→`pg_namespace` 소유 스키마 조회 qualify, per-schema migration 동작
- GIN index의 쓰기 비용, 저장 공간 증가
  - 상품명 갱신 빈도 증가 시 `fastupdate`, `gin_pending_list_limit` 재검토
- 1–2글자 키워드의 trigram 선택도 저하, index 이득 감소, 기존 경로 하락
- EXPLAIN 수준 개선, HTTP p95 개선은 별도 부하 측정 대상
