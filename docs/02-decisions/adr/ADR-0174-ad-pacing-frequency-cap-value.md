# ADR-0174: 광고 pacing, 분산 빈도 제한, 전환 가치 귀속

- 상태: 채택
- 날짜: 2026-12-15
- 관련: [#1289](https://github.com/Neo1228/ATLAS/issues/1289), [ADR-0171](ADR-0171-ad-openrtb-bidding-and-budget-ledger.md), [ADR-0172](ADR-0172-ad-budget-bucket-sharding.md), [ADR-0173](ADR-0173-ad-retail-media-order-attribution.md), [EXP-197](../../03-experiments/EXP-197-ad-pacing-frequency-cap-load.md)
- 관련 결정: [D-267](../../00-governance/decision-log.md), 후속 [ADR-0175](ADR-0175-ad-click-attribution-token-reconciliation.md)

## 문제

- 예산 샤드로 hot row 경합 해소. 다만 집행 속도는 항상 ASAP라 하루 초반 예산 소진과 오후 노출 소실 위험
- 동일 사용자 반복 노출을 막는 빈도 제한 0건, 다중 인스턴스 상한 공유 상태 저장소 0건
- 전환 이벤트는 건수만 쌓고 PAID 주문의 실제 항목 금액을 광고 성과에 귀속하지 않아 ROAS 계산 근거 0건
- 이벤트 payload hash가 전환의 `orderId`만 포함해 전환 가치 변경과 payload 충돌 구분 0건

## 결정

1. **캠페인 EVEN pacing**
   - `ad_campaign.pacing`에 `ASAP`(기본)과 `EVEN`을 둠(V50~V52). 기존 캠페인은 `ASAP`이라 동작 변경 0건
   - `EVEN`은 UTC 하루 경과 비율만큼 샤드 한도 축소, `spent + reserved + amount <= limit * elapsed / day` 조건 예약. 샤드별 조건부 UPDATE로 여러 인스턴스와 샤드 분산에서도 합계 한도 유지
   - 예산 경계는 기존 `BUDGET_EXHAUSTED` no-bid로 노출, 별도 no-bid reason 0건. 정확한 소진 원인 분리는 후속
2. **Redis 분산 frequency capping**
   - `frequency_cap_limit`(0이면 끔)과 `frequency_cap_window_seconds`(기본 3600)를 캠페인에 둠(V50~V52)
   - OpenRTB 요청의 선택 `user.id`를 SHA-256 해시하고 캠페인 ID와 함께 키 생성. 원문 사용자 ID 저장 0건
   - Redis sorted set sliding window Lua 1회 처리로 두 인스턴스가 같은 상한 공유
   - 입찰 시 bidId 슬롯을 예약하고, 경매 LOST, 예약 만료, 중복 요청 시 해제
   - 노출 과금 시 슬롯 유지
   - 캠페인 cap 설정 시 Redis provider가 없으면 `FREQUENCY_CAP_UNAVAILABLE` no-bid, Redis 장애는 `fail-open`/`fail-closed` 설정과 circuit breaker 적용
   - 식별자 없는 요청은 캠페인 빈도 제한을 적용하지 않고 `missing_identity` 지표만 증가
3. **전환 가치와 ROAS**
   - 전환 검증에서 PAID 주문의 캠페인 판매자, 소재 상품과 일치하는 항목의 `lineTotalWon` 합계를 micro-won으로 변환해 `ad_event.value_micros` 기록(V50~V52)
   - 이벤트 hash에 `orderId`와 전환 가치 포함. 일치 항목 0건 또는 금액 합산 long 범위 초과 시 전환 거절
   - `/stats` 응답에 `conversionValueMicros`와 `roas = conversionValueMicros / spendMicros` 추가. 지출 0이면 ROAS 0
4. **인프라와 경계**
   - Redis는 기존 `GlobalConcurrencyGate`와 같은 Lettuce + Lua + breaker 패턴을 사용하고 `atlas-application/provider/ad`에 배치. `atlas-ad`는 `AdFrequencyCap` 서비스 계약에만 의존
   - PostgreSQL 예산 샤드와 기존 이벤트/원장 정본은 유지. Kafka 이벤트 비동기화는 현재 동기 전환 검증 정합성이 우선이라 보류
   - Prebid Server 같은 오픈소스 bidder는 header bidding 다중 수요처 지향이라 단일 publisher retail media 범위에 부적합. 현재 OpenRTB 부분집합과 자체 auction을 유지

## 대안 비교

| 대안 | 장점 | 채택하지 않은 이유 |
|---|---|---|
| Token bucket으로 pacing | 버스트 제어 유연 | 별도 상태 저장소와 동기화 필요. DB 샤드 조건부 UPDATE로 합계 한도, 원자성 유지 가능 |
| DB 테이블로 빈도 제한 | PostgreSQL 정본 일원화 | 입찰마다 행 잠금, upsert 경합 발생. Redis 기존 패턴 재사용 대비 확장성 저하 |
| 고정 창 Redis INCR | 연산 단순 | 창 경계에서 두 배 버스트 허용. sorted set sliding window 사용 |
| 입찰 시점에 빈도 슬롯 영구 소비 | 구현 단순 | 패배, 만료 입찰이 사용자 빈도를 소모해 실제 노출 감소. 해제 경로 마련 |
| 체크아웃/주문으로 clickId 전파 | 귀속 정밀도 우수 | 주문, 결제 계약과 migration 범위가 커서 이번 전환 가치 귀속과 분리. 후속 과제 |

## 외부 사례 참고

- [Redis rate limiter](https://redis.io/docs/latest/develop/use-cases/rate-limiter/): fixed/sliding window와 Lua 원자 연산 패턴
- [Criteo Commerce Max campaign launch checklist](https://help.retailmedia.criteo.com/kb/guide/en/campaign-launch-checklist-G0w97cva9L/Steps/2301594): 일일 예산과 automated pacing 사례
- [Instacart Sponsored Products auctions](https://docs.instacart.com/ads_manager/sponsored_products/introduction_to_sponsored_products): retail media 입찰, 경쟁 구조
- [Prebid Server overview](https://docs.prebid.org/prebid-server/overview/prebid-server-overview.html): 오픈소스 header bidding auction 서버 범위

## 결과

- EVEN pacing, 분산 frequency capping, 전환 가치, ROAS를 기존 예산, 원장, 전환 계약 위에 추가
- 통합 테스트: pacing 시간 경계, 두 인스턴스 빈도 상한 공유, 해제, 전환 가치와 ROAS, 이벤트 hash 충돌
- Redis 테스트: sliding window, 만료 회수, fail-open/fail-closed

## 한계

- EVEN pacing은 하루 경과 비율 기반이며 시간대별 수요 예측과 예약 재분배 0건
- 빈도 제한은 OpenRTB `user.id`가 있는 요청에만 적용. 쿠키, 기기 ID, 동의 관리 연동은 후속
- 부하 측정은 단일 앱 인스턴스와 로컬 Redis에서 수행하고 다중 JVM 선형 확장 근거는 아님
