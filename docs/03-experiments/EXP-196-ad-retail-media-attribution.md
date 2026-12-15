# EXP-196 광고 소재와 전환의 실제 판매 상품과 주문 연결 검증

- 상태: 완료
- 날짜: 2026-12-15
- 관련: [#1287](https://github.com/Neo1228/ATLAS/issues/1287), [ADR-0173](../02-decisions/adr/ADR-0173-ad-retail-media-order-attribution.md), [D-266](../00-governance/decision-log.md)
- 선행 실험: [EXP-194](EXP-194-ad-bid-serving-baseline.md), [EXP-195](EXP-195-ad-budget-hot-row-sharding.md)

## 목적

- 광고 소재가 catalog의 실제 판매 가능 SKU와 상품에 연결되는지 검증
- 전환이 실제 PAID 주문, 판매자와 상품 일치, 선행 클릭, 클릭 후 귀속 창, bid당 1건 제약을 지키는지 검증
- 다중 인스턴스 재시도에서 같은 OpenRTB `request_id`와 `imp_id`가 중복 예약과 과금 없이 no-bid로 처리되는지 검증

## 조건

- 실행 환경: macOS arm64, Docker(Colima), JDK 25, Gradle Wrapper
- PostgreSQL 통합 테스트(Testcontainers), 전체 Spring context
- catalog `SellerService`, `ProductService`, `SellerSkuService`와 order `OrderService` 실제 서비스 사용
- 실행 명령: `./gradlew :atlas-ad:check :atlas-application:test --tests 'com.atlas.ad.AdServingIntegrationTest' --tests 'com.atlas.schema.BaselineSchemaIntegrationTest' --tests 'com.atlas.schema.EnumCheckConstraintContractTest' --console=plain`
- 2026-12-15 실행 결과: BUILD SUCCESSFUL
- 로컬 evidence stack(commit 60d97c2)에서 campaign, creative, order를 재현 SQL로 seed하고 `/api/ad/openrtb2/bid`, `/api/ad/auction-results`, `/api/ad/events` 실제 호출

## 시나리오와 결과

| 시나리오 | 기대 | 실제 |
|---|---|---|
| 판매 불가 SKU로 소재 생성 | `AdException` 거절 | 통과 |
| 판매 가능 SKU 소재 생성·활성화 | 성공, `adm`이 `/api/products/{productId}?ad_bid={bidId}` | 통과 |
| 같은 `request_id`와 `imp_id` 재입찰 | 두 번째 no-bid `DUPLICATE_REQUEST`, 샤드 예약 증가 0 | 통과 |
| 예산 2회 소진과 입찰 멱등 | 입찰 2건 성공, 세 번째 no-bid, 과금·원장 합계 일치 | 통과 |
| 클릭 없는 전환 | `AdException` 거절 | 통과 |
| PAID 주문과 상품 일치 전환 | 수용, `ad_event.order_id` 기록 | 통과 |
| 같은 bid 두 번째 전환 | `AdException` 거절 | 통과 |
| 동시 소진 경쟁 | 예산 초과 0, 성공 입찰 예약·과금 합계 일치 | 통과 |

## 판정

- 광고 소재와 전환의 실제 판매 상품과 주문 연결과 분산 중복 입찰 방지 동작 확인
- 정지 판매자·판매 중단 상품의 입찰 시점 라이브 검증, 체크아웃 clickId 자동 귀속은 후속 범위

## 실제 E2E 호출

- 입찰 `POST /api/ad/openrtb2/bid` → 경매 `POST /api/ad/auction-results` outcome `WON` → `IMPRESSION` → `CLICK` → `CONVERSION`(orderId 포함) 12회 반복
- 결과: `ad_event` IMPRESSION 12, CLICK 12, CONVERSION 12. CONVERSION 12건 모두 `order_id` 기록
- 브라우저·HTTP 클라이언트는 seed한 PAID 주문과 실제 상품이 일치하는 흐름을 사용. catalog 소재 검증과 네거티브 경로는 위 통합 테스트에서 검증

## 시각화 근거

- 파일: `evidence/pr-1288/ad1288-events.png` (Grafana `atlas-ad` panel 4, 공식 grafana-image-renderer `/render/d-solo`)
- 캡처 시각: 2026-12-15 12:02 KST(03:02 UTC)
- 시간 창: 2026-12-15 12:01:18–12:01:45 KST (epoch 1797303678–1797303705)
- 생성 명령: `load-tests/evidence/render-panel.sh atlas-ad 4 1797303678 1797303705 .local/out/ad1288-events.png`
- 입력 데이터: 위 실제 E2E 12회의 `atlas_ad_event_total` counter. CLICK accepted, CONVERSION accepted, IMPRESSION charged 세 계열이 같은 비율(0.4 ops/s)로 겹쳐 파란 선 1개로 표시
- sha256: `ad71e639ec1f1d1c4358b33994cf24cbc7459e13afe20257be51a516adfde494`

![광고 이벤트 수집 결과](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1288/ad1288-events.png)
