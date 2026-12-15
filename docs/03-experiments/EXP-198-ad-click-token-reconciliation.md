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

- 실행: `./gradlew :atlas-ad:check :atlas-order:check :atlas-application:checkstyleMain :atlas-application:checkstyleTest :atlas-application:test --tests 'com.atlas.ad.AdServingIntegrationTest' --tests 'com.atlas.schema.EnumCheckConstraintContractTest' --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.PackageLayoutRulesTest' --tests 'com.atlas.ModularDataOwnershipTest' --console=plain` → BUILD SUCCESSFUL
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

## GUI 또는 관찰 근거

증거 스택에서 실제 입찰 → 클릭 → PAID 주문 seed → 스케줄 reconciliation 흐름의 Grafana panel 캡처를 이어서 기록한다.
