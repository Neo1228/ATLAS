# ADR-0012: Catalog 목록의 결정적 순서

- 상태: ✓ 확정
- 날짜: 2026-11-04
- 결정 ID: D-067
- 관련 요구사항: FR-005, Q-010
- 관련 Issue: [Issue #120](https://github.com/Neo1228/ATLAS/issues/120)

## 배경

Catalog는 전체 상품과 Seller별 상품 목록 반환. 기존 구현은 `findAll()` 결과를 Seller별 `HashMap` 그룹으로 모으고, Seller 목록은 저장소 반환 순서 그대로 사용. 데이터베이스 조회의 명시적 정렬 부재로 응답 순서가 요청 사이에 상이.

Q-010은 상품 탐색의 우선순위와 세부 기능을 미정으로 유지. 따라서 이 결정은 검색, 추천 순위를 새로 정하지 않고 이미 존재하는 목록 API 결과의 재현에 한정.

## 결정

- 전체 상품 목록은 `sellerId`, `productId` 순 오름차순 반환
- Seller별 목록은 `productId` 순 오름차순 반환
- 각 상품의 Seller-SKU variants는 `skuId` 사전식 오름차순 반환
- UUID는 Java natural order, `skuId`는 case-sensitive `String.compareTo` 순서 사용
- 이 순서는 식별자의 재현 가능한 기술 정렬일 뿐 생성 시각, 상품 인기, 판매 우선순위, 검색 relevance와 무관
- HTTP 경로와 응답 구조 유지, Catalog service에서 정렬
- Database index와 외부 search library 미추가

## 근거와 대안

- 정렬 없는 응답은 JPA/PostgreSQL이 보장하지 않는 저장소 순서에 기대어 클라이언트마다 결과 상이
- 상품명 정렬은 이름 변경과 대소문자, 언어 규칙을 제품 정책으로 결정
- relevance/merchandising ranking은 사용자 행동, 상품 특성, 판매 목표 결정이 필요한 별도 승인 대상
- Meituan의 다중 업무 상품 순위 사례(REF-114)는 ranking을 독립된 모델링 과제로 보여 주지만 ATLAS 정렬 키는 미제시

## 현재 구현과 미결 정책

| 영역 | 상태 | 기준 |
|---|---|---|
| Pagination, keyword, category filtering | 구현 완료 | [FR-012](../../01-requirements/requirements-index.md), [ADR-0019](ADR-0019-seller-product-categories.md), [ADR-0022](ADR-0022-seller-category-hierarchy.md) |
| Ranking, personalization, new-product priority | 정책 미정 | [Q-010](../../01-requirements/requirements-index.md) |
| Query performance, index | 측정 후 결정 | [EXP-015](../../03-experiments/EXP-015-catalog-listing-performance.md), [EXP-018](../../03-experiments/EXP-018-read-query-performance.md) |

## 검증

- 전체 목록은 입력 저장소 순서가 달라도 Seller ID와 Product ID 기준 결과 동일
- Seller별 목록은 Product ID 기준 정렬
- 전체, 단건 Product 응답의 variants는 SKU ID 기준 동일 정렬
- 기존 상품 등록, 가격 변경, checkout 가격 재검증 계약 불변

## 판단 근거

- [D-067](../../00-governance/decision-log.md), [FR-005/Q-010](../../01-requirements/requirements-index.md)
- 美团技术团队, [美团搜索多业务商品排序探索与实践](https://tech.meituan.com/2021/11/19/Exploration-and-Practice-of-Multi-business-Commodities-Ranking-in-Meituan-Search.html): 다중 업무 상품 relevance ranking 사례 — 다른 서비스의 모델과 업무 목표이며 ATLAS의 ranking 또는 성능 근거와 무관 [REF-114](../../00-governance/reference-register.md)
- [ADR-0008: Catalog, Cart, Order 경계](ADR-0008-catalog-cart-order-boundaries.md)

## 구현 갱신 (2026-11-05)

- 목록 응답: `{ items, nextCursor }`
- DB keyset query에서 `limit + 1`건만 조회, 현재 페이지 Seller-SKU만 batch-load
- PostgreSQL UUID byte order 대신 두 64-bit 절반의 sign bit를 변환한 정렬 키 사용. D-067의 Java `UUID` natural order와 cursor 순서 일치
- 검색은 상품명 literal substring이며 `%`와 `_`는 wildcard 미해석
- 페이지 크기: 기본 `10`, 최대 `100`. [REF-115](../../00-governance/reference-register.md)의 Stripe `v1` API 계약 사례만 참고; ATLAS 처리 용량 근거와 무관
- 계산된 정렬 키에는 전용 index 부재. 현실적인 데이터 크기의 `EXPLAIN`, latency 측정 전까지 성능, 용량 주장 보류
- cursor는 마지막 Seller/Product ID의 Base64 표현. 인증이나 서명 토큰과 무관하며 페이지 이동 중 변경 데이터의 snapshot 일관성 미보장
