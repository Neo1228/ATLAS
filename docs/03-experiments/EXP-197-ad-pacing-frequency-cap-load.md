# EXP-197 광고 pacing·분산 빈도 제한·전환 가치 검증

- 상태: 검증 완료
- 날짜: 2026-12-15
- 관련: [#1289](https://github.com/Neo1228/ATLAS/issues/1289), [ADR-0174](../02-decisions/adr/ADR-0174-ad-pacing-frequency-cap-value.md), [D-267](../00-governance/decision-log.md)
- 선행 실험: [EXP-194](EXP-194-ad-bid-serving-baseline.md), [EXP-195](EXP-195-ad-budget-hot-row-sharding.md), [EXP-196](EXP-196-ad-retail-media-attribution.md)

## 목적

- EVEN pacing이 UTC 하루 경과 비율에 따라 이른 시간 예약을 제한하는지 확인
- Redis sliding window 빈도 제한이 두 인스턴스에서 공유되고 LOST 시 해제되는지 확인
- 전환 이벤트가 실제 PAID 주문 항목 금액을 `value_micros`에 기록하고 stats ROAS에 반영하는지 확인

## 조건과 결과

- 실행: `./gradlew :atlas-ad:check :atlas-application:checkstyleMain :atlas-application:checkstyleTest :atlas-application:test --tests 'com.atlas.ad.AdServingIntegrationTest' --tests 'com.atlas.application.provider.ad.RedisAdFrequencyCapTest' --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.PackageLayoutRulesTest' --tests 'com.atlas.ModularDataOwnershipTest' --console=plain` → BUILD SUCCESSFUL
- PostgreSQL 통합 test(Testcontainers)와 Redis 7.4 test(Testcontainers)로 실제 SQL·Lua 실행

| 검증 | 결과 |
|---|---|
| EVEN pacing 6시간 경과 예약(1원, 샤드 한도 2원) | 거절 |
| EVEN pacing 12시간 경과 예약 | 성공, 두 번째 예약은 거절 |
| 같은 사용자 두 번째 입찰(빈도 1) | no-bid |
| 다른 사용자 입찰 | 성공 |
| LOST 뒤 같은 사용자 입찰 | 성공(슬롯 해제) |
| Redis 두 인스턴스 합계 상한 | 성공 2, 세 번째 거절, release 뒤 성공 |
| Redis 만료 슬롯 회수 | 만료 뒤 성공 |
| Redis 장애 fail-open / fail-closed | 각각 허용 / 거절 |
| PAID 주문 10,000원 전환 | `value_micros` 10,000,000,000, stats ROAS 10000 |
| 같은 eventId replay / 다른 orderId 충돌 | duplicate true / 예외 |

## 부하 측정과 GUI

부하 측정 및 Grafana 캡처 결과를 이어서 기록한다.
