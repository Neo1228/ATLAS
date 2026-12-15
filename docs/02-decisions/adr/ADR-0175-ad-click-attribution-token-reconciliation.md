# ADR-0175: 광고 클릭 token 전파와 전환 대조

- 상태: 채택
- 날짜: 2026-12-15
- 관련: [#1291](https://github.com/Neo1228/ATLAS/issues/1291), [ADR-0173](ADR-0173-ad-retail-media-order-attribution.md), [ADR-0174](ADR-0174-ad-pacing-frequency-cap-value.md), [EXP-198](../../03-experiments/EXP-198-ad-click-token-reconciliation.md)
- 관련 결정: [D-268](../../00-governance/decision-log.md)

## 문제

- ADR-0173 전환 검증은 PAID 주문과 상품만 확인하고 광고 클릭이 장바구니, 결제, 주문까지 이어졌다는 증거 0건
- 같은 상품의 다른 PAID 주문을 광고 성과에 귀속할 수 있고, 광고 클라이언트 전환 이벤트 누락 시 복구 수단 0건
- 주문 테이블의 광고 내부 bid ID 직접 저장은 commerce와 ad 모듈 키, 스키마 결합

## 결정

1. **ad 모듈 소유의 불투명 token**
   - 입찰 예약 생성 시 `ad_<UUID>` token 생성, `ad_bid_reservation.attribution_token` UNIQUE 저장(V55)
   - OpenRTB `adm` 링크는 `/api/products/{productId}?ad_bid={bidId}&ad_click={token}` 형태로 token 전달
   - token은 상품, 캠페인 의미 없는 불투명 문자열이며 commerce는 token 형식과 소유자를 모름
2. **commerce의 범용 attribution 슬롯**
   - `shopping_cart_item.attribution_token`(V53), `order_item.attribution_token`(V54) 추가. 광고 전용 FK와 enum 0건
   - 장바구니 담기 API 선택 `attributionToken`을 최대 128자로 정규화해 저장. 수량 변경 요청 token 부재 시 기존 token 유지
   - checkout이 cart item 스냅숏을 주문 항목으로 복사. cart와 order는 Atlas-ad 의존 0건
3. **전환 API의 token 대조**
   - `/api/ad/events`의 `CONVERSION`은 주문 항목 `attributionToken`과 예약 token 일치, 판매자와 상품/sku 일치, PAID, CHARGED, 클릭, 귀속 창, 전환 가치 조건을 모두 통과해야 수용
   - token 불일치 또는 token 없는 주문은 `EVENT_CONFLICT` 거절
   - `OrderViewResponse.Item` 공개 응답은 token 미노출, 전환 검증은 `OrderService.findPaidAttributionsForOrder` 내부 계약으로 token·금액 조회
4. **서버 측 reconciliation**
   - order 공개 계약 `OrderService.findPaidAttributions(tokens)`가 PAID 주문 항목 token, 판매자, 상품, sku, line total 반환
   - order repository는 `order_item.attribution_token` 부분 인덱스(V56)로 조회
   - `AdServingService.reconcileConversions()`가 CHARGED, 클릭 존재, 전환 없음, token 보유, 종료되지 않은 예약 후보를 keyset cursor로 페이지 조회
   - 후보 token과 PAID 주문 항목 seller, product/sku, `clickAt <= paidAt <= clickAt + attributionWindow` 일치 확인, 예약 행 잠금 뒤 `order-paid:<bidId>` 이벤트 멱등 삽입, 전환, `value_micros`, `order_id` 기록
   - 무매칭 후보는 귀속 창이 지나면 `conversion_closed_at`으로 종료해 다음 배치 starvation 방지, 결제 시각은 `purchase_order.updated_at` 사용
   - `AdConversionScheduler`가 `atlas.ad.conversion-reconcile-interval-millis`(기본 30초) 주기 실행, 실패 횟수 metric 기록
   - 재실행과 동시 실행은 전환 이벤트 존재 또는 `ON CONFLICT DO NOTHING`으로 추가 전환 0건
5. **대안과 경계**
   - 외부 adtech cookie/clickId 콜백 무조건 모방 대신 API-first, 외부 광고 네트워크 부재 구조에 맞는 서버 token과 주문 계약 조회 선택
   - JWT/HMAC 서명 token 대신 DB UNIQUE token 조회 선택. 예약, 주문 대조 조회 필요하며 token 폐기, 회전은 DB 상태로 관리
   - checkout 요청 token 직접 전달 대신 cart item 보존으로 품목별 attribution과 수량 변경 유지

## 결과

- 광고 클릭 token의 cart → checkout → order_item 보존, 공개 전환 API의 변조, 타 주문 귀속 거절
- PAID 주문 생성 뒤 클라이언트 callback 부재 시에도 reconciliation 작업자의 전환 1회 기록
- 기존 예산, 원장, 빈도 제한, stats ROAS 계약 유지
- 검증: `AdServingIntegrationTest` token 전파, 타 주문 거절, reconciliation 1회와 재실행 0회, 기존 전환·예산 테스트 통과

## 한계

- token은 URL 노출 bearer 값이며 탈취 시 다른 구매자 사용 가능. 로그인 세션·쿠키 바인딩, token 회전은 후속
- reconciliation 최대 실행 주기 지연, 주문 생성·결제 완료 시점 이벤트 대신 주기 조회 복구
- reconciliation은 bid당 전환 1건과 일치하는 PAID 항목 첫 1건 기준이며, 공개 전환 API는 같은 token의 일치 항목 금액을 합산
- 환불, 취소 뒤 전환 가치 역분개, 재계산 0건이며 전환은 결제 시점 값으로 고정
- legacy null token 예약과 주문 항목은 공개 전환 API에서 양쪽 null 일치 시만 허용하고 reconciliation 후보에서는 제외
- 다중 상품 주문의 항목별 token 저장은 지원하나 한 주문의 복수 광고 token 귀속 규칙은 후속
