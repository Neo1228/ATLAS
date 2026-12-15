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

- 실행: `./gradlew :Atlas-ad:check :Atlas-application:checkstyleMain :Atlas-application:checkstyleTest :Atlas-application:test --tests 'com.atlas.ad.AdServingIntegrationTest' --tests 'com.atlas.application.provider.ad.RedisAdFrequencyCapTest' --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.PackageLayoutRulesTest' --tests 'com.atlas.ModularDataOwnershipTest' --console=plain` → BUILD SUCCESSFUL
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

## 부하 측정

- 조건: measure-lock 단독, evidence stack commit 83a63e2b + Redis overlay(`ATLAS_AD_FREQUENCY_CAP_ENABLED=true`), 단일 앱 JVM, PostgreSQL, Redis 1대, 500/s 20초, 사용자 pool 2,000, 캠페인 빈도 상한 2/3600초, ASAP pacing
- 실행: `load-tests/evidence/stack.sh k6 ad1289 ad-bid-load.js -e BASE_URL=http://application:8080 -e AD_SITE_ID=<seller> -e AD_USER_POOL=2000 -e RATE=500 -e DURATION=20s`
- k6 결과: 요청 9,997, p95 6.24ms, 평균 2.21ms, threshold 실패(503 72건, 0.72%)
- 결과 지표: `FREQUENCY_CAPPED` no-bid 8,899건, 빈도 슬롯 예약 1,026건, 입찰 1,026건, load shedding normal 503 72건
- 해석:
  - 두 번째부터 같은 사용자 빈도 슬롯은 Redis sliding window 거절, 슬롯 예약 건수와 입찰 성공 건수 일치
  - 72건 503은 measure-lock 단독 조건 normal priority load shedding 503 꼬리이며 빈도 제한과 별도 지표
  - 다중 JVM 확장성과 Redis failover 측정 0건

## 전환 E2E

- PAID 주문 10,000원(`order_item` 1건)에 대해 서로 다른 20개 bid의 `IMPRESSION` → `CLICK` → `CONVERSION(orderId)`를 실제 HTTP로 호출
- DB: `ad_event` IMPRESSION 20, CLICK 20, CONVERSION 20, order_id 20, `value_micros` 합계 200,000,000,000(= 20건 × 10,000원)
- Prometheus: `atlas_ad_conversion_value_micros_total` 200,000,000,000

## GUI

### Redis 빈도 제한 결과

![빈도 제한 결과](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1290/ad1289-freqcap-tight.png)

- 파일: `evidence/pr-1290/ad1289-freqcap-tight.png`, 공식 grafana-image-renderer panel 6
- 시간 창: 2026-12-15 12:29:29–12:29:46 KST (epoch 1797305369–1797305386)
- 생성 명령: `load-tests/evidence/render-panel.sh Atlas-ad 6 1797305369 1797305386 <out.png>`
- 보는 법: capped(초록) 약 188 ops/s에서 0으로 감소, reserved(노랑) 약 19 ops/s. 두 계열 모두 빈도 제한 원자 연산 결과
- sha256: `33ecdd42934a5ee60912370d4ea0a0961ec31ebcd5f8d062dfd1490888b7a438`

### no-bid 사유

![no-bid 사유](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1290/ad1289-nobid-tight.png)

- 파일: `evidence/pr-1290/ad1289-nobid-tight.png`, panel 3, 같은 시간 창
- 보는 법: `FREQUENCY_CAPPED` 계열만 188 ops/s에서 감소. 부하 구간의 no-bid가 빈도 제한 때문임을 확인
- sha256: `95e7da392f22e8e0a5494f633c46d9d76ee2bff05a0d498ac436d584c7f3af46`

### 전환 귀속 금액

![전환 귀속 금액](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1290/ad1289-value-tight.png)

- 파일: `evidence/pr-1290/ad1289-value-tight.png`, panel 7
- 시간 창: 2026-12-15 12:36:42–12:37:00 KST (epoch 1797305802–1797305820)
- 생성 명령: `load-tests/evidence/render-panel.sh Atlas-ad 7 1797305802 1797305820 <out.png>`
- 보는 법: 3초 간격 전환 8회로 증가한 `value_micros` counter 변화율(원/초)이 1.5K에서 3.4K로 상승
- sha256: `fbcd5f7920363c84f33b44a1d5bafc1ee55059a83f6bdfd53ade0e356f0fcd5d`
