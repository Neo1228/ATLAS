# ADR-0173: 광고 소재와 전환의 실제 상품, 주문 연결

- 상태: 채택
- 날짜: 2026-12-15
- 관련: [#1287](https://github.com/Neo1228/ATLAS/issues/1287), [ADR-0171](ADR-0171-ad-openrtb-bidding-and-budget-ledger.md), [ADR-0172](ADR-0172-ad-budget-bucket-sharding.md), [EXP-196](../../03-experiments/EXP-196-ad-retail-media-attribution.md)
- 관련 결정: [D-266](../../00-governance/decision-log.md), 후속 [ADR-0175](ADR-0175-ad-click-attribution-token-reconciliation.md)

## 문제

- 기존 atlas-ad는 광고주(판매자)와 소재 SKU를 catalog의 실제 상품과 대조하지 않고 임의 SKU 소재 생성 허용
- 랜딩 링크가 실제 상품 API가 아닌 `/products/sku/{sku}`이며 정지 판매자와 판매 중단 상품 소재 활성화 허용
- 전환 이벤트는 bidId만 받아 실제 주문과 무관하게 수용, 클릭 없는 전환과 같은 bid 반복 전환 차단 0건
- 다중 인스턴스에서 같은 OpenRTB `request_id`와 `imp_id` 재시도 시 예약 2건 시도로 DB unique 위반 500 노출, 예약 예산 rollback 누락 경로

## 결정

1. **소재는 판매 가능한 실제 SKU에만 연결**
   - `createCreative`와 `activateCampaign`은 catalog의 `SellerSkuService.findOrderableSellerSku(sellerId, skuId, ONLINE_STORE)`로 판매자 정지 여부, 상품 ACTIVE, 온라인 판매 채널, SKU 소유, 존재를 확인
   - 통과한 `productId`를 `ad_creative.product_id`에 저장(V46). OpenRTB `adm` 랜딩은 `/api/products/{productId}?ad_bid={bidId}`로 실제 상품 상세 API를 가리킴
   - 판매 불가 SKU는 기존 `CatalogException(PRODUCT_NOT_ORDERABLE)` 409 계약으로 거절. 비입찰 경로의 정지 판매자 소재는 활성화 단계에서 차단
2. **전환은 실제 PAID 주문과 최근 클릭에만 귀속**
   - `CONVERSION` 이벤트는 `orderId` 필수. `OrderService.find(orderId)`로 주문을 읽고 `OrderState.PAID`와 주문 항목의 `sellerId`, `productId`(또는 `landingSkuId`) 일치를 확인
   - 예약이 선택한 소재를 기억하도록 `ad_bid_reservation.creative_id`(V47), 전환 주문을 기록하도록 `ad_event.order_id`(V48) 추가
   - 전환은 예약이 `CHARGED`(노출 과금 완료)이고, 같은 bid에 CLICK 이벤트가 선행하며, 전환 시각이 클릭 후 last-click 귀속 창(기본 7일, `atlas.ad.attribution-window-millis`) 안일 때만 수용
   - 같은 bid의 전환은 예약 행 `FOR UPDATE` 잠금으로 직렬화하고 `ad_event` 존재를 확인해 1건만 허용
   - 주문 미존재, 비 PAID, 상품 불일치, 클릭 없음, 창 밖 전환, 중복 전환은 `AdException(EVENT_CONFLICT)` 또는 `INVALID_REQUEST`로 거절
3. **다중 인스턴스 중복 입찰 멱등성**
   - `ad_bid_reservation`의 유일성을 `(request_id, imp_id, campaign_id)`에서 `(request_id, imp_id)`로 바꿈(V49, migration-lint 예외 사유 기록). OpenRTB `request_id`는 요청마다 전역 유일하다는 계약
   - 예약 INSERT를 `ON CONFLICT (request_id, imp_id) DO NOTHING`으로 바꾸고, 충돌 시 방금 잡은 샤드 예산을 해제하고 `no_bid(DUPLICATE_REQUEST)` 반환
   - 같은 요청이 다른 인스턴스에 재전송돼도 두 번째 예약, 과금 0, 500 대신 no-bid로 응답
4. **인프라 활용과 경계**
   - 정본 저장소는 PostgreSQL 유지. catalog, order 모듈의 공개 service/dto/model/exception 계약에만 의존, repository와 entity 직접 의존 0
   - Redis는 빈도 제한(frequency capping) 후속 후보, Kafka는 이벤트 스트림 고도화 후보로 검토했으나 현재 정합성 요구는 DB 조건부 제약과 주문 JOIN으로 충분. 외부 Prebid Server는 다중 bidder 수요 확인 뒤 도입
   - checkout, order HTTP 계약에 clickId를 강제로 넣지 않고, 광고 시스템이 실제 주문을 검증하는 서버 간 이벤트 계약으로 연결

## 대안 비교

| 대안 | 장점 | 채택하지 않은 이유 |
|---|---|---|
| 소재 SKU를 문장열로만 저장 | 구현 단순 | 판매 중단 상품, 정지 판매자 광고 노출, 실제 상품과 랜딩 불일치 |
| 전환을 클라이언트 신고만 신뢰 | 구현 단순, 외부 연동 0건 | 가짜, 중복 전환과 클릭 없는 전환이 성과를 오염 |
| checkout 요청에 adClickId를 직접 저장 | 귀속 시작점이 명확 | 주문, 결제, 체크아웃 계약과 migration 전면 변경. 현재 요구는 실제 PAID 주문 대조로 달성 가능 |
| Redis 클릭/전환 카운터로 우선 저장 | 빠른 집계 | DB 정본과 이중화, 장애 시 귀속 유실 복구 복잡. 빈도 제한에 별도 검토 |
| request_id별 응답을 재응답 | 클라이언트 재시도 응답 동등 | 입찰 응답 본문 저장이 필요. 현재는 예약 중복, 이중 과금 차단과 DUPLICATE_REQUEST no-bid 우선 |

## 외부 사례 참고

- [Criteo Retail Media: Attribution](https://help.retailmedia.criteo.com/kb/guide/en/about-attribution-sZH1iCyq5L/Steps/1034909): 같은 상품 구매 기준 attribution과 클릭 기반 귀속 정의
- [CitrusAd Direct platform attribution](https://developers.citrusad.com/integration/docs/direct-platform-attribution): 클릭 기반, 노출 기반 전환 귀속 구분
- [IAB Europe Retail Media Measurement Standards](https://iabeurope.eu/wp-content/uploads/IAB-Europe-Retail-Media-Measurement-Standards-Final-V1-April-2024.pdf): retail media 노출, 전환 측정 기준

## 결과

- 소재 생성, 활성화에서 판매 불가 SKU와 판매자 상태를 catalog 기준으로 거절
- 전환 이벤트가 존재하지 않는 주문, 비 PAID 주문, 상품 불일치, 클릭 없는 전환, 창 밖 전환, 중복 전환을 거절하고 통과 시 `order_id`를 기록
- 중복 `(request_id, imp_id)` 입찰은 샤드 예약 해제 뒤 `DUPLICATE_REQUEST` no-bid. 분산 인스턴스 재시도에서 예약 중복, 초과 예약 0
- 검증: `AdServingIntegrationTest` 5개 시나리오, schema 계약, 모듈 경계, CI

## 한계

- 입찰 시점 catalog 판매 가능성 실시간 재검증 0건. 소재 등록, 활성화 시점 검증 후 소재 스냅샷을 사용하며, 판매 중단 뒤 입찰 차단은 후속 라이브 체크 또는 캐시 검토
- 전환은 체크아웃에 clickId를 저장하는 브라우저 자동 귀속이 아니고 서버 간 이벤트 호출로 연결. 다중 상품 주문의 클릭-상품별 last-click 분배는 후속
- 다중 인스턴스 중복 입찰은 DB 유일 제약으로 막지만 2 JVM 부하 실측은 이 결정 범위 밖
