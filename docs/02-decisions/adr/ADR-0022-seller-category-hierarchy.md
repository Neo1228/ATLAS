# ADR-0022: Seller 상품 분류 계층과 하위 탐색

- 상태: 계층 결정 유지, Product 단일 Category 연결은 D-083으로 대체
- 결정: [D-077](../../00-governance/decision-log.md)
- 추적: [Issue #168](https://github.com/Neo1228/ATLAS/issues/168), [PR #169](https://github.com/Neo1228/ATLAS/pull/169)
- 요구사항: [FR-012 / BR-012 / INV-009 / Q-010](../../01-requirements/requirements-index.md)
- 대체 범위: [D-074 / ADR-0019](ADR-0019-seller-product-categories.md)의 flat-only 분류 모델, Seller 소유권과 계층, V18 데이터 보존은 유지
- Product Category cardinality는 [D-083](../../00-governance/decision-log.md)으로 대체

## 배경

D-074의 flat category는 Seller별 분류와 상품 필터 제공. Seller storefront의 상위 분류 기반 하위 상품 탐색은 미지원. Global taxonomy owner와 공통 분류 기준은 결정 전, Seller 분류만 확장

## 결정

### 계층 구조

- `ProductCategory`에 nullable `parentCategoryId`를 추가하는 adjacency list 구조
- Category는 같은 Seller 안에서 parent 보유, root는 parent 부재
- `UNCATEGORIZED`는 root로 유지
- Product 단일 Category 연결은 당시 결정이며 현재 기준은 [D-083](../../00-governance/decision-log.md) 참조
- V20은 `(seller_id, parent_category_id)` composite FK와 self-parent CHECK 추가
- 기존 Category는 모두 root 유지, Product 연결은 수정 미적용

### parent 변경

- Parent 변경은 Catalog transaction의 Seller row `PESSIMISTIC_WRITE` lock 후 category ownership과 descendant 확인, 저장
- 같은 Seller의 parent 변경을 직렬화, 동시 multi-node cycle 방지
- DB 제약은 same-Seller parent와 self-parent만
- Multi-node cycle 검사는 transaction 내 Catalog service의 책임
- 직접 SQL로 hierarchy를 변경하는 경로는 미지원

### filter와 cursor

- Seller-scoped category filter는 선택 Category의 모든 descendant 상품 포함, recursive CTE 사용
- 기존 Seller scope, UUID keyset order, public/management visibility 유지
- 새 listing cursor는 v4
- Category filter 없는 legacy v1/v2/v3는 계속 허용
- flat exact-match 의미의 기존 category-filtered cursor는 subtree pagination과 비호환이라 거절

## 근거와 대안

| 대안 | 판단 |
|---|---|
| Flat category 유지 | 구조는 가장 단순하지만 상, 하위 탐색 요구 미충족 |
| Seller-owned single-parent tree | 소유권과 단일 모델 유지, storefront 확장, cycle 검사와 recursive query 비용 |
| Global taxonomy, Seller mapping | 공통 marketplace 탐색에 유리, taxonomy owner와 변경 정책 결정 전 |
| Closure table, materialized path | subtree read는 빠르지만 중복 관계와 write 동기화 필요, query evidence 전 미도입 |
| Seller row lock | 같은 Seller parent 변경 직렬화의 correctness guard, 동시성 비용은 측정 뒤 재검토 |

## 용량 가정

- 프로필: `P0` / `S0` — 용량 주장 미해당; 문서 자체가 성능 향상 / 최대 category 수 / 사용자 수 / RPS/TPS / production SLO 미주장 명시
- 근거: recursive CTE subtree listing은 새 query shape, 대표 데이터 `EXPLAIN (ANALYZE, BUFFERS)` 전 index 미추가; Seller row lock 동시성 비용은 측정 뒤 재검토
- 신뢰도: 해당 부재(기능 / 정합성 검증); 누락 가정: category 깊이 / 팬아웃, subtree 크기, 동시 parent 변경률
- 상세: [capacity-claim-register](../capacity-claim-register.md#5-문서별-등록)

## 결과와 한계

- V20 migration과 Seller parent API 추가
- `PUT /api/sellers/{sellerId}/product-categories/{categoryId}/parent`로 parent 지정, `DELETE`로 root 복귀
- Parent 변경은 같은 Seller 단위로 직렬화, DB constraint만으로 다중 노드 cycle 차단 불가
- Catalog service transaction 경계를 우회하는 write 금지
- Recursive subtree listing은 새 query shape
- `(seller_id, parent_category_id)` index는 추가하지 않음, representative data의 `EXPLAIN (ANALYZE, BUFFERS)`와 관측 결과로 필요성 판단
- 성능 향상, 최대 category 수, 사용자 수, RPS/TPS는 미주장
- production SLO도 미주장
- Global taxonomy, multi-category/tag, category delete/archive, ranking/search/ML은 별도 결정
- Product multi-category는 [D-083](../../00-governance/decision-log.md)에서 후속 결정

## 검증

- PostgreSQL Testcontainers: V19→V20 upgrade와 기존 Category/Product 보존
- same-Seller FK, cross-Seller와 self parent 거절
- Catalog integration: 동시 반대 방향 move에서 하나만 commit
- subtree pagination, cursor v4/legacy 호환성
- public, Seller visibility
- 결합 검증: `./gradlew --no-daemon --rerun-tasks check :atlas-application:bootJar`
- 결과: 40 suites, 200 tests, 0 failures/errors/skips, `bootJar` 성공
- 동시성 correctness 확인이며 부하, 성능 benchmark는 아님

## 검증 상태

- `측정`: `./gradlew --rerun-tasks check :atlas-application:bootJar`, 40 suites, 200 tests, 실패 0
- `측정`: PostgreSQL Testcontainers V19→V20 upgrade, 기존 Category/Product 보존
- `가정`: category 깊이 / 팬아웃, subtree 크기, 동시 parent 변경률
- `설계상 제외`: 부하 / 성능 benchmark, RPS/TPS와 production SLO
- `운영 게이트`: 신규 PostgreSQL Testcontainers 검증은 Docker provider 초기화 실패로 실행 0건

## 참고 자료

- [REF-119 / REF-120](../../00-governance/reference-register.md): Meituan, Shopify 분류 사례, 문제 맥락만 참고
- global taxonomy, NLP/CV/VLM, 외부 규모는 ATLAS 설계 근거로 미일반화

## D-083 — 다중 category assignment

### 연결 모델

- Product는 같은 Seller의 Category 하나 이상에 연결, `UNCATEGORIZED`는 root이자 단독 지정 category
- `product.primary_category_id` non-null same-Seller composite FK로 Product별 Category 보장
- 추가 연결은 `product_category_assignment`의 `(seller_id, product_id, category_id)` composite PK와 same-Seller FK로 저장

### 교체 규칙

- 생성 요청의 `categoryIds` 누락, 빈 목록은 Seller의 `UNCATEGORIZED`로 지정
- 수정 요청은 비어 있지 않은 `categoryIds` 목록으로 기존 연결 전체 교체
- 수정 집합에 현재 primary가 남으면 primary 유지
- 제거되면 UUID 오름차순 첫 Category를 primary로 승격, request 순서나 정렬 결과만으로 기존 primary 변경 금지
- Category-set replacement는 seller-scoped Product row에 `PESSIMISTIC_WRITE` lock
- primary와 additional assignment 전체 교체를 같은 transaction에서 직렬화
- Null, 중복 ID, `UNCATEGORIZED` 혼합은 `INVALID_REQUEST`, 다른 Seller의 Category ID는 `NOT_FOUND`

### 응답과 filter

- 응답 `categoryIds`는 UUID 오름차순
- Category filter는 선택 node와 descendants의 primary, additional 연결 Product를 중복 없이 반환
- Seller scope, visibility, name query, UUID order 보존
- cursor v4 보존

### API와 migration

- API 수정 경로는 `PUT /api/sellers/{sellerId}/products/{productId}/categories`
- 이전 singular `categoryId` 계약의 호환 경로 미제공
- V29는 기존 `category_id`를 `primary_category_id`로 rename, additional assignment table 생성
- 기존 Product 연결과 same-Seller FK 보존
- `:atlas-catalog:test`와 `:atlas-application:compileTestJava` 통과
- 신규 PostgreSQL Testcontainers 검증은 Docker provider 초기화 실패로 실행 0건
