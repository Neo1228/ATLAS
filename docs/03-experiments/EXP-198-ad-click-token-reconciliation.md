# EXP-198 광고 클릭 token 전파 검증

- 상태: 검증 완료
- 날짜: 2026-12-15
- 관련: [#1291](https://github.com/Neo1228/ATLAS/issues/1291), [ADR-0175](../02-decisions/adr/ADR-0175-ad-click-attribution-token-reconciliation.md), [D-268](../00-governance/decision-log.md)
- 선행 실험: [EXP-196](EXP-196-ad-retail-media-attribution.md), [EXP-197](EXP-197-ad-pacing-frequency-cap-load.md)

## 목적

- 광고 입찰 token이 장바구니, checkout, 주문 항목까지 보존되는지 확인
- 공개 전환 API가 주문 항목 token 불일치를 거절하는지 확인
- 서버 reconciliation 작업자가 PAID 주문 전환을 한 번만 기록하고 재실행 시 중복이 없는지 확인

## 조건과 결과

- 실행: `./gradlew :Atlas-ad:check :Atlas-order:check :Atlas-application:checkstyleMain :Atlas-application:checkstyleTest :Atlas-application:test --tests 'com.atlas.ad.AdServingIntegrationTest' --tests 'com.atlas.schema.EnumCheckConstraintContractTest' --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.PackageLayoutRulesTest' --tests 'com.atlas.ModularDataOwnershipTest' --console=plain` → BUILD SUCCESSFUL
- PostgreSQL 통합 test(Testcontainers)와 Redis test(Testcontainers)로 실제 SQL·Lua 실행

| 검증 | 결과 |
|---|---|
| 입찰 `adm`의 `ad_click` token 생성 | `ad_` 접두 token |
| 장바구니 token 설정 뒤 수량만 변경 | 기존 token 유지 |
| cart → checkout → order_item | 같은 token 보존 |
| 다른 token 주문으로 전환 | `AdException` 거절 |
| 같은 bid에 같은 eventId replay | duplicate true |
| PAID 주문 reconciliation | 1건 전환, `value_micros`·`order_id` 기록 |
| reconciliation 재실행 | 추가 전환 0건 |

## 실제 E2E 흐름

- evidence stack commit ab4c3232에서 catalog 상품, SKU, 광고 캠페인, 소재 seed
- `POST /api/ad/openrtb2/bid` 응답 `adm`에서 `ad_click=ad_<UUID>` token 추출
- 경매 WON 전이, `POST /api/ad/events`로 IMPRESSION·CLICK 호출, 각 입찰에서 추출한 서로 다른 `ad_click` token을 가진 PAID 주문 항목 2건(10,000원, 20,000원) seed
- `AdConversionScheduler`가 자동으로 `order-paid:<bidId>` 이벤트 2건을 기록
- DB: `ad_event` IMPRESSION 2, CLICK 2, CONVERSION 2, order_id 2, `value_micros` 합계 30,000,000,000
- Prometheus: `atlas_ad_event_total{type="CONVERSION",result="reconciled"}` 2, `atlas_ad_conversion_value_micros_total` 30,000,000,000

## GUI

### 광고 이벤트 수집 결과

![광고 이벤트 수집 결과](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1292/ad1292-events.png)

- 파일: `evidence/pr-1292/ad1292-events.png`, Grafana `Atlas-ad` panel 4
- 시간 창: 2026-12-15 13:16:16–13:16:31 KST (epoch 1797308176–1797308191)
- 캡처 시각: 2026-12-15 13:18 KST
- 생성 명령: `load-tests/evidence/render-panel.sh Atlas-ad 4 1797308176 1797308191 <out.png>`
- 보는 법: 노랑 IMPRESSION charged와 초록 CLICK accepted 감소, 파랑 CONVERSION reconciled 증가. 클라이언트 전환 요청 없이 서버 작업자가 기록한 계열
- sha256: `152538a4acb5948a055e2f43272166fb1ec52ddf3e7875e1a7da5f3fa76cf28d`

### 전환 귀속 금액

![전환 귀속 금액](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1292/ad1292-value.png)

- 파일: `evidence/pr-1292/ad1292-value.png`, panel 7
- 시간 창: 2026-12-15 13:16:25–13:16:45 KST (epoch 1797308185–1797308205)
- 생성 명령: `load-tests/evidence/render-panel.sh Atlas-ad 7 1797308185 1797308205 <out.png>`
- 보는 법: 전환 2건(10,000원, 20,000원)의 `value_micros` counter 증가로 원/초가 약 ₩650에서 ₩1,000까지 상승 뒤 감소
- sha256: `3a409f1ac9053ca618f974e621c0abe08476570ad895fb300edbb01da0b73194`
