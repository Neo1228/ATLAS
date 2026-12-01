# ADR-0034: 구매자 product wishlist

- 상태: 채택
- 날짜: 2026-11-16
- 관련 이슈: [#285](https://github.com/Neo1228/ATLAS/issues/285)
- 관련 결정: D-086, D-092

## 맥락

- ATLAS: 장바구니와 구매 흐름 제공
- 관심 상품을 checkout 대상과 분리해 저장하는 기능: 부재
- 장바구니: 수량, seller별 주문, checkout, 재고 예약 연결
- 관심 목록 재사용 시 의미와 생명주기 혼합

## 결정

1. **구매자 소유 wishlist**
   - `/api/buyers/{buyerRef}/wishlist` 사용
   - `AccountOwnershipInterceptor`: JWT account와 buyerRef 소유권 확인
   - 다른 계정 buyerRef 접근 거부
2. **상품 식별자 저장**
   - 현재 상세, 가격 snapshot 미복사
   - `productId`와 `savedAt`만 보존
   - `ProductService.findProduct`: 상품 존재, 공개 조회 가능성 확인
   - 상세 정보: 기존 catalog product API 조회
3. **멱등성, 제약**
   - `(buyer_ref, product_id)` 복합 primary key: 중복 차단
   - 추가: `ON CONFLICT DO NOTHING`
   - 삭제: 행 부재 시에도 성공하는 멱등 동작
   - product FK: cascade로 삭제 상품 찌꺼기 참조 정리
4. **제한된 조회**
   - limit 기본 20 / 최대 100 / offset 최대 10,000
   - 정렬: `saved_at DESC, product_id DESC`, 동률 안정
   - 페이지 응답: `productId`, `savedAt`, `hasMore`만 반환
   - 상품·가격 정보: 기존 catalog API 조회
5. **장바구니와 분리**
   - wishlist 변경: cart / admission / inventory reservation / order / payment / settlement 미기록
   - 저장: 재고 예약·구매 약속 미해당

## 결과

- 구매자: 나중에 살 후보를 로그인 기기 간 보존, catalog 상세는 최신 값 확인
- `buyerRef`: 기존 계정 식별 계약 준수
- wishlist table: 계정 도메인 내부 buyer FK 직접 참조 미사용
- HTTP 소유권: interceptor 강제
- 가격·상품명 snapshot 미보존, 저장 당시 상태 재현 불가
- 과거 가격 추적·가격 하락 알림: 이 결정 범위 밖
- 결과 table: V35 migration 생성
- 복합 key, product FK, buyerRef 비공백 제약, 페이지 index 사용

## 데이터 흐름

```mermaid
flowchart LR
    A[JWT account] --> B[buyerRef ownership check]
    B --> C[Wishlist HTTP API]
    C --> D[Catalog ProductService validation]
    C --> E[buyer_wishlist_item]
    E --> F[productId + savedAt page]
    F --> G[Catalog product detail API]
    E -. no mutation .-> H[Cart / inventory / order / payment / settlement]
```

## 검증 기준

- 같은 buyer/product 저장 반복 시 한 행만 유지, 최초 `savedAt` 보존
- 잘못된 product FK와 공백 buyerRef: PostgreSQL 제약 거부
- 저장/삭제/조회: 본인 buyerRef 한정, page size와 offset 제한
- page order: 저장 시각 내림차순, productId 내림차순 안정, `hasMore` 정확
- migration 및 Testcontainers PostgreSQL 통합 검증 통과
