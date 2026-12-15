# ADR-0171: OpenRTB 광고 입찰과 예산 원장(Atlas-ad)

- 상태: 채택
- 날짜: 2026-12-15
- 관련: [#1283](https://github.com/Neo1228/ATLAS/issues/1283), 외부 계획 문서(저장소 밖)
- 관련 결정: [D-264](../00-governance/decision-log.md)
- 관련 실험: [EXP-194](../../03-experiments/EXP-194-ad-bid-serving-baseline.md), [EXP-195](../../03-experiments/EXP-195-ad-budget-hot-row-sharding.md), [EXP-196](../../03-experiments/EXP-196-ad-retail-media-attribution.md)
- 후속 결정: [ADR-0172](ADR-0172-ad-budget-bucket-sharding.md), [ADR-0173](ADR-0173-ad-retail-media-order-attribution.md)

## 문제

- 광고 입찰, 집행을 ATLAS에 포함하려면 기존 결제, 재고, 정산과 분리된 광고 예산 원장과 입찰 상태가 선행 요건
- 외부 계획의 Kotlin, MySQL, Prebid Server, Kafka, Valkey, Criteo/iPinYou를 그대로 들여오면 현재 Java 25, PostgreSQL 모듈러 모놀리스와 중복 인프라가 생김
- 입찰 경로에서 예산 한도 확인과 예약이 분리되면 동시 입찰 때 한도 초과 집행이 생김
- 노출 이벤트 재전송이나 같은 입찰의 노출 중복이 과금을 두 번 남기지 않는 기준

## 도메인 모델과 불변식

| 개념 | 이 시스템의 의미 | 소유 |
|---|---|---|
| 광고주(Advertiser) | ATLAS Seller. 캠페인과 소재의 소유자 | `ad_campaign.seller_id` |
| 캠페인(Campaign) | 기간, 사이트, 지면, 일일 예산, 입찰 CPM을 가진 집행 단위 | `ad_campaign` |
| 소재(Creative) | 제목, 이미지 URL, 랜딩 SKU, 크기를 가진 표시 단위 | `ad_creative` |
| 노출 지면(Placement/Site) | `site.id`와 `banner.w/h`로 표현되는 외부 매체 지면 | 입찰 요청 |
| 입찰(Bid) | 캠페인의 CPM으로 한 번의 노출 기회에 제시하는 가격. 현재 first-price | `ad_bid_reservation` |
| 예약(Reservation) | 입찰 응답~노출 사이에 잡아 둔 예산. 상태 전이로 소유권을 표현 | `ad_bid_reservation` |
| 노출(Impression) | 실제 렌더링 확인. 과금이 발생하는 유일한 이벤트 | `ad_event`, `ad_billing_ledger` |
| Win/Loss notice | 경매 결과 통지. 승리만 노출 과금 대상, 패배는 예산 즉시 해제 | `ad_bid_reservation` |
| 일일 예산 버킷 | UTC 날짜별 한도와 `spent`, `reserved`의 합을 유지하는 원장 | `ad_budget_bucket` |

도메인 불변식:

1. `spent_micros + reserved_micros <= limit_won * 1,000,000`이 모든 버킷 행에서 항상 성립
2. 입찰 상태 전이는 `RESERVED -> WON|CHARGED|RELEASED|EXPIRED`, `WON -> CHARGED|EXPIRED`만 허용하며 과금은 `CHARGED`에서 한 번만 발생
3. 같은 `(request_id, imp_id, campaign_id)` 입찰 응답은 멱등이며, 같은 bid의 노출은 한 번만 과금
4. 이벤트 `event_id`는 payload 해시와 함께 대조하고, 다른 payload로 재사용하면 거절
5. 과금 합계는 `ad_billing_ledger`의 `CHARGE` 합과 같고, 예약 합계는 활성 예약 금액 합과 일치(`reconcile`)
6. 만료된 예약은 아무도 과금하지 않은 사실을 상태 전이로 남기고 예산을 돌려줌

운영자, 매체, 광고주의 책임 경계:

- 광고주 API는 캠페인, 소재, 예산, 성과 조회만 다루고, 노출, 클릭 수집은 매체 호출 경로로 분리
- 예산의 정합성은 애플리케이션 락이나 캐시가 아니라 PostgreSQL 조건부 UPDATE와 원장 제약으로 보장
- 외부 광고주 결제(지갑 입금)는 이 모듈 범위 밖. 현재 예산은 가상의 일일 한도이고 실제 정산과 분리

## 결정

1. **새 Gradle 모듈 `Atlas-ad`(`com.atlas.ad`)로 분리**
   - 광고주 캠페인, 소재, 예산 버킷, 입찰 예약, 이벤트, 원장을 이 모듈 table과 서비스가 소유(후속 ADR-0173에서 catalog, order 공개 계약 의존 추가)
   - HTTP 경계는 `Atlas-application`의 `controller.ad`가 노출하고, 서비스는 `AdCampaignService`(광고주 관리, 조회)와 `AdServingService`(입찰, 이벤트, 만료 회수) 두 계약으로 나눔
   - 이유: 계획의 DSP 역할은 기존 주문, 결제 원장과 다른 불변식(예산, 입찰, 노출)을 가지므로 모듈 경계 근거를 가짐
2. **OpenRTB 2.x 부분집합과 내부 단일 입찰자**
   - `POST /api/ad/openrtb2/bid`는 `id`, `imp`(banner w/h, bidfloor, bidfloorcur), `site.id`, `tmax`, `cur`를 받고 `seatbid.bid`를 돌려줌. 입찰 불가는 `204`
   - 외부 Prebid Server와 다중 DSP는 초기 범위 밖. 가격은 first-price 고정 CPM이며 `imp`마다 최대 1건 입찰
   - 광고 소재는 임의 HTML을 저장하지 않고 `headline`, `imageUrl`, `landingSkuId`, 크기만 받아 서버가 이스케이프한 `adm`을 생성
3. **KRW micro-won 예산 원장과 조건부 UPDATE**
   - 금액은 내부적으로 micro-won(1 KRW = 1,000,000) 정수를 사용. 일일 예산은 원 단위 `daily_budget_won`, 입찰가 `bidCpm`은 원 단위 CPM(소수 6자리 이하), 노출 비용은 `bidCpmMicros / 1000`(원 단위 CPM이 1,000 미만으로 0이 되는 입찰은 거절)
   - `ad_budget_bucket(campaign_id, budget_date)`의 `spent_micros + reserved_micros + amount <= limit_won * 1000000` 조건부 UPDATE 한 번으로 예약하고, 같은 transaction에서 `ad_bid_reservation`을 `RESERVED`로 생성
   - 상태 전이: `RESERVED -> WON -> CHARGED`, `RESERVED -> RELEASED`(패배), `RESERVED|WON -> EXPIRED`(만료 스케줄러). 노출 이벤트는 예약 행을 `FOR UPDATE`로 잠가 같은 입찰의 중복 노출을 먼저 차단
   - `ad_billing_ledger`는 입찰별 `CHARGE` 1건만 허용. `AdCampaignService.reconcile`는 버킷 합계와 원장, 활성 예약 합계를 맞춰 대조
4. **처리 지연과 동기 이벤트**
   - 입찰은 요청 `tmax`와 `atlas.ad.internal-deadline-millis` 중 작은 값을 내부 deadline으로 사용. deadline을 넘긴 입찰은 `NO_BID(DEADLINE)`
   - 이벤트는 `event_id` PK와 payload 해시로 재전송을 멱등 처리하고, `event_id` 충돌 시 페이로드가 다르면 `409`로 거절
   - 성과 집계는 초기에는 SQL 집계로 시작. Kafka/Valkey와 비동기 파이프라인은 입찰량, 지연 측정에서 필요가 확인될 때 별도 ADR로 도입
5. **보안, 운영**
   - `/api/ad/openrtb2/bid`, `/api/ad/auction-results`, `/api/ad/events`는 매체 호출용 공개 경로. 캠페인 관리 API는 인증된 `/api/sellers/{sellerId}/ad-campaigns/**`
   - 만료 회수는 `AdExpiryScheduler`가 주기 실행하고, 설정은 `atlas.ad.*`(TTL 300초, 내부 deadline 25ms, 배치 200, 주기 30초)
   - table 6개는 application Flyway `V44`와 `config/module-table-ownership.txt`의 `app ad` 소유로 기록

## 외부 사례 참고

- [메신저, 배달 도메인 광고 플랫폼의 플레이북(Meituan, 2022-03-03)](https://tech.meituan.com/2022/03/03/Exploration-and-Practice-of-Advertising-Engine.html): 예산 필터를 입찰 후보 평가 앞단에 두는 단계 분리와 공통 광고 객체 모델을 강조. 이 모듈은 캠페인 기간, 사이트, 크기, 원장 상태를 후보 조회에서 먼저 걸러 입찰마다 불필요한 소재 탐색을 축소
- [배민 API Gateway의 업무 부하 분리와 load shedding(우아한형제들)](https://techblog.woowahan.com/2523/): 입찰 같은 실시간 경로는 업무 요청과 분리한 진입 보호가 필요. ATLAS는 기존 priority load shedding 아래에 입찰 경로를 두고, 내부 deadline(`atlas.ad.internal-deadline-millis`)을 넘으면 즉시 no-bid로 종료
- [Prebid Server /openrtb2/auction 문서](http://docs.prebid.org/prebid-server/endpoints/openrtb2/pbs-endpoint-auction.html): OpenRTB 요청, 응답의 `id`, `imp`, `seatbid`, `bid`, `impid` 계약을 참고. 외부 Prebid Server 도입은 이 모듈의 입찰 계약과 예산 원장이 안정된 뒤 Gecko, Go/Java 중 선택
- [PubMatic bid throttling 사례](https://pubmatic.com/blog/bid-throttling-efficient-infrastructure/): 모든 요청에 입찰하지 않도록 bidder 쪽 처리 예산과 throttling 상태를 분리. 후속 후보: 입찰 RPM 상한과 pacing 상태

## 대안 비교

| 대안 | 장점 | 채택하지 않은 이유 |
|---|---|---|
| Kotlin/MySQL 별도 서비스 | 계획 원문과 동일한 독립 서비스 | 현재 저장소 스택 중복, 운영 복잡도 증가. 모듈러 모놀리스 안에서 모듈 경계로 충분 |
| Prebid Server Java 즉시 도입 | 실제 다중 bidder 경매 | 초기 수요 미검증. OpenRTB 요청, 응답 계약과 입찰 상태를 먼저 검증 |
| Kafka 이벤트 파이프라인 | 높은 이벤트 처리량 | 초기 트래픽 목표와 측정 근거 부재. 동기 DB + 멱등 이벤트로 시작 |
| CPM 대신 CPC/전환 과금 | 광고주 친화적 | 전환 attribution과 검증된 노출, 클릭 경로가 먼저 필요(CMP 노출 과금 먼저) |
| 예산을 애플리케이션 락으로 동기화 | 단순해 보이지만 다중 인스턴스에서 깨지고 DB 조건부 UPDATE보다 검증 어려움 | 다중 인스턴스에서 깨지고, DB 조건부 UPDATE가 더 짧고 검증 가능 |

## 영향

- 새 모듈 jar 의존과 application controller, scheduler, migration 1개(V44) 추가
- `ad_*` table은 `Atlas-ad` 소유. 다른 모듈의 직접 읽기, 쓰기 0건
- 관리 API 경로 `/api/sellers/{sellerId}/ad-campaigns/**`, 입찰 경로 `/api/ad/openrtb2/bid`, 결과 통지 `/api/ad/auction-results`, 이벤트 `/api/ad/events`
- 후속 후보: Prebid Server 연동, 비동기 통계 집계, 다중 bidder 경매, 외부 광고주 계정 모델(전환 attribution은 ADR-0173에서 일부 구현)
