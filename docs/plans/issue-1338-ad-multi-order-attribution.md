# 한 광고 클릭에 여러 주문이 연결될 때 전환과 환불의 귀속 일치

- Refs #1338 · [Issue #1338](https://github.com/Neo1228/ATLAS/issues/1338) · △ 로컬 구현 · 검증 대기 · 난이도 상 · 2026-12-16
- 기준: `main` `5d9d63ac27686c341274003c651ff2b2214ff9a0`. 기준 코드와 제안 설계를 보존하고 구현 내역을 덧붙였다. 빌드·테스트·서버·장애 주입·부하·실측은 **실행하지 않음**. 합성 입력과 목표는 **추정**이며 관측 성과가 아니다.

## 목적

**한 번의 클릭으로 여러 주문이 결제되면 매출로 더한 주문과 환불 때 뺀 주문이 달라 광고주가 잘못된 성과를 볼 수 있다.**

먼저 이 차이를 같은 주문 세트로 재현한다. 전환 한 건의 주문, 귀속 항목, 손실 근거를 하나로 고정할 수 있는지 검증한다. 광고비 대비 매출액(ROAS)의 분자가 대상이다. 실제 고객 환불이나 노출 과금이 잘못됐다고 추론하지 않는다.

- 성공 기준: 같은 시점에 같은 후보를 읽으면 명시·자동 경로의 주문과 항목 집합이 동일하다. 입찰당 전환은 최대 1건, 적격 입력을 처리한 뒤에는 정확히 1건이다. 선택 외 항목과 누락·중복 보정은 0건, 원 전환과 항목 합 차이는 0 micro-won이다. 과거 원 전환과 확정 마감값 변경은 0건이다.
- 범위 밖(Non-goals): 반복 구매 전부의 구매 가치 합산, 광고비·결제·환불 원장 재계산, 다중 판매자 분쟁의 배분 정책 변경, 과거 행 수정, 이메일·알림 전송, 실서비스 부하, #1339의 이력 탐색 최적화, #1340의 마감 제어.
- 첫 행동: 아래 명령으로 현재 단일 주문 테스트를 확인한 뒤 `AdServingIntegrationTest`에 **A·B가 모두 보이는 시점**의 반례를 추가한다. 기존 경로와 후보의 차이를 확인하기 전에는 새 표나 락을 추가하지 않는다.

## 근거와 설계

### 사실(Fact): 기준 커밋에서 조회 경로가 갈라지는 지점

아래 경로는 저장소 루트 기준이다. `AD` = `Atlas-ad/src/main/java/com/atlas/ad`, `ORD` = `Atlas-order/src/main/java/com/atlas/order`, `APP` = `Atlas-application/src/main/java/com/atlas/application`, `IT` = `Atlas-application/src/test/java/com/atlas`, `RES` = `Atlas-application/src/main/resources`다.

| 근거 | 현재 계약과 차이 |
|---|---|
| [AdServingServiceImpl](../../Atlas-ad/src/main/java/com/atlas/ad/service/impl/AdServingServiceImpl.java) 420–475, 501–582, 632–643 | `collectEventInTransaction`에서 지정 주문만 먼저 계산해 해시를 만든다. 동일 ID를 검사한 뒤 `resolveConversion(..., true)`에서 예약을 잠그고 다시 계산한다. 명시 등록은 요청의 `occurredAt`을 마지막 클릭과 비교한다. |
| [OrderAttributionRepository](../../Atlas-order/src/main/java/com/atlas/order/repository/OrderAttributionRepository.java) 26–63 | `findPaidByTokens`는 200개씩 나눠 PAID 항목을 읽고 `o.updated_at AS paid_at`을 쓴다. 전용 결제 시각이 아니다. SQL 정렬 뒤 Java UUID 자연순으로 다시 정렬한다. `findPaidByOrderId`는 해당 주문만 읽는다. [V56](../../Atlas-application/src/main/resources/db/migration/V56__order_item_attribution_token_index.sql)은 일반 부분 인덱스다. [V59](../../Atlas-application/src/main/resources/db/migration/V59__ad_bid_attribution_token_concurrent_unique.sql)의 유일성은 예약 쪽이다. |
| `AD/service/impl/AdServingServiceImpl.java` 672–756, [AdBidRepository](../../Atlas-ad/src/main/java/com/atlas/ad/repository/AdBidRepository.java) `findConversionCandidates` | `reconcileConversions`는 한 트랜잭션에서 전 페이지를 돈다. 후보별로 클릭 이후 창 내 `paidAt`을 고르지만 주문을 구분하지 않고 합산한다. 잠금 전에 읽은 `matched`의 첫 주문 ID·시각과 전체 항목을 저장한다. 자동 조회는 현재 시각 이후의 클릭과 `conversion_closed_at`이 있는 예약을 거른다. |
| `AD/service/impl/AdServingServiceImpl.java` 796–882, [OrderServiceImpl](../../Atlas-order/src/main/java/com/atlas/order/service/impl/OrderServiceImpl.java) 656–746 | `reconcileAdjustmentsFor`는 기록된 주문 한 건으로 완료 환불과 확정 손실을 구한 뒤 스냅숏 항목만 차감한다. 먼저 환불을 빼고 잔액 기준으로 분쟁·역전을 배분한다. `backfillConversionItems`도 그 주문 하나만 읽는다. |
| [V62](../../Atlas-application/src/main/resources/db/migration/V62__ad_conversion_adjustment.sql), [V65](../../Atlas-application/src/main/resources/db/migration/V65__ad_conversion_daily_snapshot.sql) | 전환 부분 유일 인덱스, 원 전환 변경 거부, 항목 복합 PK와 양수 제약, 보정 키·출처 유일성, 일별 마감 불변을 제공한다. `ad_conversion_item` 자체가 전환과 같은 주문 소속인지는 제약으로 보장하지 않는다. |
| [AdServingIntegrationTest](../../Atlas-application/src/test/java/com/atlas/ad/AdServingIntegrationTest.java) 238–345, 374–603 | 명시 등록 테스트는 주문을 만든 다음 클릭을 기록한다. 반면 자동 대조는 클릭 뒤 주문을 만든다. 정상 테스트의 타임라인을 그대로 둔 채 두 경로에 결제 시각 검사를 공통 적용하면 기존 기대가 깨질 수 있다. |

### 가정(Assumption) → 반증 방법

| 가정과 근거 | 검증과 기각 조건 |
|---|---|
| H1. 같은 토큰의 A·B가 먼저 보이면 자동 경로만 과대 합산한다. 조회와 합산에 주문별 제한이 없다. | 같은 입력의 복제 세트로 A 명시, B 명시, 자동을 각각 실행한다. `order_id`, 항목 집합, 금액과 차감 출처를 비교한다. 적격 주문 둘이 실제 반환되는데도 경로별 차이가 없다면 H1을 기각하고 호출 시각·실제 SQL을 재확인한다. |
| H2. 잠금 전 읽은 항목은 경합 중 오래될 수 있다. 예약 락은 주문 커밋을 막지 않는다. | 다른 연결로 예약 락을 보유하고 첫 조회 뒤 더 앞선 시각의 A를 커밋한다. 락 해제 후 후보가 A를 보는지 확인한다. 동기화 지점을 증명하지 못한 회차는 재현으로 세지 않는다. |
| H3. 잠금 후 주문 재조회 비용은 중복 방지로 감수할 수 있다. | 토큰당 주문 1·2·20건과 무매칭에서 SQL 수, 보유 시간, p95를 비교한다. 비용 한도를 넘으면 페이지 조회는 존재 확인용으로만 쓰고 결정을 내리는 재조회는 유지한다. |

### 미결(Open question)과 진행 기본값

1. 반복 구매 전체를 성과로 인정할 것인가? 승인 전 실험은 [FR-028~030](../01-requirements/requirements-index.md)의 입찰당 한 건과 [ADR-0183](../02-decisions/adr/ADR-0183-ad-conversion-refund-adjustment.md)의 한 주문 내 합산을 따른다. 여러 주문을 모두 귀속해야 한다면 이 설계 채택을 중단한다.
2. `purchase_order.updated_at`이 결제 후에도 움직이는가? `ORD/persistence/entity/PurchaseOrder.java`의 `updateState`는 이를 갱신한다. PAID 이후 환불·배송·운영 복구 경로에서 전후 값을 저장한다. 변하면 이를 결제 시각이라고 부르지 않고 불변 시각의 별도 결정 전에는 자동 전환하지 않는다.
3. 명시 경로의 유효 시각과 과거 혼합 행 처리 권한은 미확정이다. 아래 안은 정책 후보이며 기존 사업 지표를 고쳐 쓰지 않는다. 명시적 주문이 선택과 다르면 다른 주문으로 몰래 바꾸지 않는다.

### 대안과 선택

| 방법 | 장점 | 비용·결론 |
|---|---|---|
| 한 입찰에 한 주문, 그 주문의 일치 항목 전부 | 전환·보정의 주문 ID를 하나로 설명한다. 기존 스키마 재사용 | 잠금 뒤 재조회, 명시 거절 증가 가능. **후보** |
| 여러 주문 전체를 귀속 | 반복 구매를 포착한다 | 다대다 연결, 주문별 손실 상한·이관·감사 필요. 요구 확인 전 보류 |
| 첫 항목만 선택하거나 먼저 온 요청에 맡김 | 변경량이 작다 | 같은 주문의 두 번째 상품을 놓치거나 요청 순서에 따라 결과가 달라진다. 기각 |

## 시각화

`C`는 결정에 사용한 마지막 클릭이다. 같은 트랜잭션이라도 별도 주문 표에 대한 전역 시각 일치가 저절로 생기지는 않는다. **예약 락 이후의 주문 조회에서 보인 집합**을 기준으로 정하고, 이후 커밋은 재선택 근거로 쓰지 않는다.

```mermaid
sequenceDiagram
    participant Client as 명시 요청
    participant Auto as 자동 대조
    participant Ad as 예약과 전환
    participant Orders as 주문 읽기 계약
    Client->>Ad: 동일 이벤트 조회와 예약 잠금
    Auto->>Ad: 같은 예약 잠금 대기
    Ad->>Ad: 재전송, 기존 전환, 클릭 C 확인
    Ad->>Orders: 잠금 뒤 토큰으로 PAID 재조회
    Orders-->>Ad: 적격 A 두 항목, B 한 항목
    alt 요청 주문이 B이고 선택은 A
        Ad-->>Client: 409, 새 전환 없음
    else 선택과 일치
        Ad->>Ad: A 전환과 항목 두 건을 한 번에 커밋
        Ad-->>Client: 200
    end
    Ad-->>Auto: 락 획득 뒤 이미 있으면 건너뜀
    Auto->>Ad: 없으면 같은 선택 절차로 재조회 후 저장
    Ad->>Orders: A 주문의 확정 손실만 재조회
```

## 변경 범위와 구현 순서

아래는 최초 계획 커밋 `1b6dd22f`의 설계와 검증 순서다. 현재 구현과 남은 검증은 이어지는 절에 구분했다.

1. `IT/ad/AdServingIntegrationTest.java`: 기존 `createCampaign`, `paidOrder`, `insertRefund`, `insertProviderLoss`를 확장한다. 시각·주문 UUID를 주입하고 두 번째 SKU를 같은 상품에 등록한다. 서로 다른 판매자는 다른 주문으로 만들고 `buyer_checkout.total_won`도 실제 합과 맞춘다. 기존 `conversionRequiresClickPaidMatchingOrderAndIsOncePerBid`의 정상 입력은 클릭 후 결제로 보정하고, 클릭 전 결제는 별도 거절 사례로 남긴다. 기존 통과를 지우지 말고 변경 전 결과를 보관한다.
2. `AD/service/impl/AdServingServiceImpl.java`: `ConversionAttribution`에 선택한 결제 기준 시각을 더한다. 두 경로가 공통으로 호출하는 순수 함수 `selectAttribution`(제안)에 예약의 토큰·판매자·소재, C, 창, 후보 목록을 넘긴다. `sellerId`와 토큰 일치, `productId` 일치 **또는** `landingSkuId` 일치, `C <= paidAt <= C + window`를 모두 만족하고 결정 시각보다 미래가 아닌 항목만 유지한다. `paidAt` 오름차순, 동률은 `UUID.toString()`의 소문자 고정 길이 사전순으로 고른다. Java UUID 자연순을 암묵적으로 쓰지 않는다. 가장 앞선 주문 ID만 남기고 항목 ID 중복·상이한 가격은 오류로 중단한다. 항목별 `Math.multiplyExact(lineTotalWon, 1_000_000L)`와 `Math.addExact`로 합산한다. 0 이하·오버플로는 신규 기록 없이 격리한다.
3. `AD/repository/AdEventRepository.java`: 기존 `findEventPayloadHash` 외에 전환 재시도용 `event_type, bid_id, order_id, value_micros, payload_hash, received_at`을 한 번에 읽는 계약을 추가한다. 반환형은 `AD/persistence/projection/AdProjections.java`에 둔다. 같은 이벤트는 신규 후보 조회보다 먼저 **저장 금액으로 기존 해시 형식을 재현**한다. 고정 `occurredAt`과 주문 ID가 같으면 성공 응답의 `duplicate=true`, 다르면 충돌이다. 시각 생략 요청은 첫 수신 시각을 쓰는 기존 정책 때문에 저장 정밀도 손실이 가능하다. 신규 처리부터 생략 시 해시 입력에 고정 표식과 버전을 쓰고, 기존 행은 원본 해시가 일치할 때만 중복을 인정한다. 불분명한 기존 요청을 성공으로 간주하지 않는다.
4. `collectEventInTransaction`과 `reconcileConversions`: 예약 `findReservationForUpdate` 후 중복과 전환 존재 여부부터 재검사한다. 클릭 기록도 같은 예약을 먼저 잠그도록 `CLICK` 분기를 맞춰 최신 클릭이 확정 도중 바뀌지 않게 한다. `findLatestClickAt`에 결정 시각 상한을 전달한다. `ORD/service/OrderService.java`의 `findPaidAttributions(List.of(token))`으로 재조회하여 공통 함수에 넘긴다. 잠금 전 페이지 결과는 후보 힌트일 뿐이다. 비어 있고 창이 만료된 후보도 락 안에서 클릭·주문을 다시 보아 정말 없을 때만 닫는다. `AD/repository/AdBidRepository.java`의 최종 조회는 `conversion_closed_at`도 확인한다. 만료로 이미 닫힌 예약에 도착한 입력은 별도 계수·검토하고 자동 재개하지 않는다.
5. 명시 `POST /api/ad/events`는 [AdServingController](../../Atlas-application/src/main/java/com/atlas/application/controller/ad/AdServingController.java)와 [GlobalExceptionHandler](../../Atlas-application/src/main/java/com/atlas/application/exception/GlobalExceptionHandler.java)의 응답을 유지한다. `orderId` 누락·형식 오류·존재하지 않는 주문은 400 `INVALID_REQUEST`, 비적격·선택 불일치·이미 다른 전환은 409 `AD_CONFLICT`, 신규·동일 재시도는 200이다. 거절 응답에 선택된 타인의 ID는 넣지 않는다. 요청 시각도 기존 창을 통과해야 한다. 토큰이 있는 경우 저장 `ad_event.occurred_at`은 양쪽 모두 선택 주문 `paidAt`으로 통일하는 안을 별도 검토한다. 해시 입력의 요청 시각과 실적 귀속일은 다르다. 기존 null 토큰은 **명시 경로에서만** 양쪽 null, 지정 주문 범위, 이전 요청 시각 계약을 보존한다. 토큰 없는 전체 주문 조회는 하지 않는다.
6. 선택된 이벤트와 `AD/repository/AdConversionAdjustmentRepository.java`의 `insertItem`을 한 트랜잭션에 넣는다. `insertEvent`의 `ON CONFLICT (event_id)`만으로 다른 ID의 동일 입찰 경쟁을 처리할 수 없다. 락 아래 존재 검사가 주 방어, V62가 마지막 방어다. 항목 중간 실패 시 전체 롤백 후 **새 트랜잭션**에서 다시 조회한다. 자동 경로는 현재 한 주기 전체가 롤백될 수 있으므로 첫 실험은 경계를 유지하고 잠금 비용을 측정한다. 긴 대기가 재현될 때만 예약별 트랜잭션 분리를 별도 비교한다.
7. 보정은 기존 `findAttributionRefunds`·`findAttributionLosses`를 쓴다. 저장 주문과 스냅숏 소속이 다르거나 항목 합계가 다른 과거 행은 자동 재작성하지 않는다. 읽기 전용 대조로 `MIXED`, `NO_ITEMS`, `NO_SOURCE`, `VALUE_MISMATCH`를 분리한다. `ad_event`와 `ad_conversion_item`을 광고 저장소에서 읽고 해당 주문 항목은 주문 서비스로 읽어 대조한다. 소속 확인이 불가능하면 혼합으로 확정하지 않는다. 테스트에서만 원시 주문·이벤트를 별도 조회하여 운영 코드와 독립 비교한다.
8. 스키마·마이그레이션·공개 DTO·의존성 추가 없음. 새 경로 비활성화는 `RES/application.yml`과 `AD/config/AdProperties.java`에 제안하는 `atlas.ad.attribution-mode=legacy|single-order|pause`를 사용한다. 기본값 legacy, pause에서는 기존 재전송 조회만 유지하고 신규 귀속·후보 만료만 보류한다. 신규 명시 요청은 재시도 가능 응답으로 구분하도록 `AD/exception/AdException.java`와 `APP/exception/GlobalExceptionHandler.java`에 전용 503 매핑을 추가한다. 일반 `EVENT_CONFLICT`의 409를 바꾸지 않는다. 불명확한 값은 시작 시 거부한다.

## 구현 내역과 계획 대비 조정

- `AdServingServiceImpl`의 `collectConversion`과 `reconcileSingleOrder`가 `selectAttribution`을 함께 쓴다. 토큰이 있으면 잠금 뒤 주문을 다시 읽고 선택한 주문의 시각과 항목을 고정한다. 클릭도 같은 예약을 잠근다. 과거 재전송은 주문을 다시 고르기 전에 저장 금액·시각 해시와 대조한다. 시각 생략은 새 기록부터 버전 표식을 쓴다.
- `AdServingService.auditConversionAttribution`은 소유 모듈 조회 계약을 통해 과거 자료를 읽기 전용으로 분류한다. 이미 확정된 손실 배분과 후발 환불이 충돌하는 경우를 `ALLOCATION_DRIFT`로 추가했다. 후보와 정지 모드는 이를 자동으로 재배분하지 않는다. 근거 없는 과거 항목 복원은 기존 모드에서만 유지한다. 원 전환·일별 스냅숏·결제 원장은 수정하지 않는다.
- 별도 마이그레이션은 없다. `ATLAS_AD_ATTRIBUTION_MODE`는 `application.yml`, `.env.example`, `compose.yaml`에 연결했다. 정책·실험 승인 전 기본값은 `legacy`다. 입력 정지와 마감 정지는 별도다. [운영 가이드](../operations-guide.md)의 순서를 따른다.
- `AdAttributionFixture`로 실험용 주문·손실 입력을 공유한다. 기존 통합 시험에 추가한 30,000원 반례와 별도로 [EXP-223](../03-experiments/EXP-223-ad-multi-order-attribution.md)에서 25,000원 + 7,000원 반례를 대조하도록 했다. 비용 측정에는 결제 호출과 빈도 제한을 포함하지 않는다. 공통 계측이 있는 같은 바이너리의 두 모드를 비교하므로 변경 전 바이너리 성능이라고 부르지 않는다.
- `purchase_order.updated_at`은 결제 성공의 전용 불변 시각이 아니다. 운영 중 변경 이력과 혼합 건수는 확인하지 않았다. 자동 경로는 주기 전체 트랜잭션을 유지하고, 격리 보류는 관측용이며 확정 전표를 고치지 않는다. #1339가 탐색을 바꿀 때 `inspectAttribution`의 보류 결과를 성공으로 소거하지 않아야 한다. #1340에는 미해결 보정과 실제 귀속일을 넘겨야 한다.
- **실행하지 않음**: 아래 빌드·단위·통합·부하 시험과 앱 재기동, 장애 주입, 운영 대조. 결과와 정책 승인이 있어야 ADR과 기본값을 결정한다.

## 검증

### 고정 입력과 독립 판정식

합성값은 모두 **추정 실험 조건**이다. UTC `2026-12-01T00:00:00Z`를 C로 두고 테스트 Clock과 SQL의 값을 맞춘다. 예산 예약 → WON → IMPRESSION → CLICK 순서로 만들고 노출 과금 1원 여부를 먼저 조회한다. A는 C+1초에 같은 상품의 두 SKU(수량 2 × 10,000원, 수량 1 × 5,000원), B는 C+2초에 7,000원, 다른 판매자 D는 8,000원이다. 같은 토큰, 다른 checkout이다. 할인은 기본 0원이다. 경로마다 별개 입찰과 같은 **논리적** 입력을 사용한다. ID를 그대로 재사용하려면 독립 DB로 나눈다.

- 독립 기대값: A의 25,000,000,000 micro-won, 항목 2개, B와 D의 귀속 0. 현행 자동 합은 32,000원으로 **추정**하며 실행 전 관측값으로 인용하지 않는다. A의 첫 SKU 1개 완료 환불 뒤 15,000원, 그 뒤 확정 분쟁 3,000원은 잔액 10,000:5,000에 2,000원·1,000원 배분, 최종 12,000원이다.
- 전환별 `gross = Σ(수량 × 단가 − 항목 할인) × 10⁶`, `net = gross + Σdelta`, `0 ≤ net ≤ gross`, 건수는 `net > 0`일 때 1. 독립 기대표는 시드와 손실 입력에서 생성한다. `ad_conversion_item`·보정 행만 다시 합쳐 기대값으로 쓰지 않는다. 순액이 우연히 같아도 주문·항목·출처가 다르면 실패다.
- `GET /api/sellers/{sellerId}/ad-campaigns/{campaignId}/stats`는 마감 전 지정 UTC 날짜로 조회한다. `AdCampaignServiceImpl.statsResponse` 기준 지출 0이면 ROAS 0, 아니면 소수 6자리 HALF_UP이다. 마감 후에는 원본과 후발 차이를 따로 검증한다.

### 테스트 행렬

| 유형 | 입력·실행 순서 | 기대 결과와 볼 값 |
|---|---|---|
| 정상·반례 | A만 → A+B+D → B만을 독립 실행. 각 집합에서 A 명시·B 명시·자동 실행 | 선택 주문만 수용. A+B+D일 때 B 명시는 409, 신규 행 0. 항목 ID 집합·원금·전환 수·ROAS 확인 |
| 동률 | 같은 시각, UUID 앞 8자리 `7fffffff`와 `80000000`, 나머지 동일. 반환 배열을 역전 | 사전순 앞 주문 선택. SQL과 Java의 정렬 차이가 결과를 바꾸지 않음 |
| 경계 | C−1µs, C, C+604800000ms, 종료+1µs. 요청 시각과 결제 시각을 각각 이동. 클릭 없음·미래 클릭·후속 클릭도 분리 | 양끝 포함, 바깥과 무클릭은 신규 전환 0. 창 종료 직전 적격 결제는 대조가 늦어도 아직 열려 있으면 수용. 자정을 넘긴 요청은 저장 귀속일 확인 |
| 중복·경합 | 별도 연결 2개로 A 명시와 자동을 barrier에서 동시에 실행. 같은 ID·같은 시각, 다른 주문, 다른 이벤트 ID로 재전송 | 전환 1, 스냅숏 2, 과금 1. 먼저 확정한 이벤트의 동일 재시도만 duplicate. 자동 선점 시 다른 ID 명시는 409 |
| 순서 역전 | B만 커밋 → 예약 락 대기 중 A 커밋 → 해제. 별도로 B 확정 후 과거 시각 A 도착 | 전자는 A, 후자는 B 유지. 뒤늦은 A의 환불로 B를 깎지 않는다. 실제 커밋 순서와 선택 시점을 로그에 남김 |
| 환불·분쟁 | B 전액 환불 → A PENDING → COMPLETED → HOLD → POSTED → 재실행. 별도 회차에 손실 도착 순서 역전 | 기본 시나리오는 25,000 → 15,000 → 12,000원. B 관련 차감 0. 순서 역전 시 최종 출처별 재배분과 실제 기록 차이까지 비교. 이미 고정된 배분과 다르면 별도 보정 정책 미결로 격리하고 통과로 세지 않음 |
| 실패·재기동 | 두 번째 항목 INSERT에 테스트 전용 오류 주입. 별도 연결이 예약 락 보유, 시험 `lock_timeout=500ms`. 커밋 직후 응답도 유실 | 롤백이면 이벤트와 항목 모두 0, 재시도 성공 후 한 세트. 응답 유실이면 재조회·중복만 발생. 재기동은 DB 유지 후 앱 컨텍스트만 재생성 |
| 과거·청구 경계 | null/null 명시, 한쪽만 null, 기존 혼합, 스냅숏 없는 레거시, 이미 마감, 1원 할인 나머지, long 곱셈 범위 초과 | 레거시 정상 유지, 혼합 행 읽기 전용 분리. 마감 행 원본 해시 불변. 범위 초과는 부분 저장 없이 확인 가능한 오류 |
| 재배포·부하 | 기존 버전만 쓰는 단계 → 신규 쓰기 정지 → 전 노드 후보 전환. 무매칭 200개 뒤 적격 1개, 주문 밀도별 입력 반복 | 구버전·신버전 혼용 기록 0. 다음 페이지 적격 누락 0. 대기·조회·완료 수와 격리 건수를 함께 기록 |

경합 시험은 `CountDownLatch`로 두 연결을 맞추고 `pg_stat_activity`의 차단 관계로 실제 대기를 확인한다. 임의 sleep으로 순서를 가정하지 않는다. 미완료 Future는 실패로 남긴다. 오류 주입은 전용 Testcontainers DB와 시험 대역에서만 한다.

### 측정 조건과 판정

- 기준선 A는 같은 신규 시험을 얹은 현행 처리, 후보 B는 단일 주문 선택만 변경한다. JDK 25, PostgreSQL 18.6, Redis 7.4, Hikari 최대 32, 자동 스케줄링 꺼짐은 기존 통합 시험 기준이다. 기존 150ms 예약 기한이 실험을 방해하지 않도록 고정 Clock이나 두 조건 공통의 별도 시험 설정을 쓴다. 호스트·컨테이너 CPU/메모리 한도와 캐시·GC를 기록한다.
- **추정**: 조건당 100건 웜업 제외, 주문 밀도별 1,000입찰, 경합 순서별 100회, A/B와 B/A를 번갈아 4쌍. 한 번에 8개 연결의 혼합 부하와 단일 연결을 분리한다. 입력 해시·실행 순서·쿼리 수·락 대기·완료 p50/p95/p99·실패와 미완료를 저장한다. 각 회차의 p95와 쌍별 차이를 제시한다.
- 금액·출처 오류 또는 예기치 않은 5xx가 한 건이라도 있으면 채택 보류. **추정** 비용 경보는 단일 주문 p95가 기준선 대비 20% 초과한 쌍이 4쌍 중 3쌍 이상일 때다. 이때 [AdEventRepository](../../Atlas-ad/src/main/java/com/atlas/ad/repository/AdEventRepository.java)와 주문 조회를 분리해 `EXPLAIN (ANALYZE, BUFFERS)`로 확인하고 개선 주장 없이 재판정한다. 합성 실험으로 운영 발생률을 추산하지 않는다.

### 실행 명령과 산출물

해당 worktree 루트에서 실행한다. 아래 기준선 명령은 현재 존재하는 클래스만 대상으로 한다. Docker는 로컬 전용이다. Colima는 [README](../../README.md)의 현재 context 소켓을 따른다.

```bash
set -euo pipefail
export JAVA_HOME=/opt/homebrew/opt/openjdk@25
export ATLAS_TEST_FORKS=1
unset ATLAS_TEST_SHARD ATLAS_DB_SLOW_QUERY_THRESHOLD_MS
if [[ $(docker context show) == colima* ]]; then
  export DOCKER_HOST="$(docker context inspect --format '{{.Endpoints.docker.Host}}')"
  export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
fi
docker info --format '{{.ServerVersion}}'
export ATLAS_OUT="$PWD/.local/out/issue-1338/$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$ATLAS_OUT"
git rev-parse HEAD > "$ATLAS_OUT/revision.txt"
./gradlew :Atlas-application:bootJar :Atlas-ad:check --console=plain
./gradlew :Atlas-application:test --rerun-tasks --console=plain \
  --tests 'com.atlas.ad.AdServingIntegrationTest' \
  --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.ModularDataOwnershipTest' \
  --tests 'com.atlas.PackageLayoutRulesTest' | tee "$ATLAS_OUT/baseline.log"
```

추가한 시험: `Atlas-ad/src/test/java/com/atlas/ad/service/impl/AdAttributionSelectionTest.java`는 순수 선택·동률 검증, `IT/ad/AdAttributionRaceIntegrationTest.java`는 실제 락과 실패, `IT/ad/AdAttributionLoadTest.java`는 환경 변수로 켜는 합성 부하 전용이다. `ATLAS_OUT`에 `cases.csv`, `timings.csv`, `summary.csv`, `pairs.csv`를 쓴다. 부하 클래스 자체가 양쪽 모드와 순서를 바꾸고 조건별로 새 DB를 준비한다. 기존 `load-tests/ad-bid-load.js`는 전환·환불 부하 대용으로 쓰지 않는다.

```bash
./gradlew :Atlas-ad:test --tests 'com.atlas.ad.service.impl.AdAttributionSelectionTest' --rerun-tasks
./gradlew :Atlas-application:test --rerun-tasks --tests 'com.atlas.ad.AdServingIntegrationTest' \
  --tests 'com.atlas.ad.AdAttributionRaceIntegrationTest' --console=plain | tee "$ATLAS_OUT/integration.log"
ATLAS_1338_LOAD=1 ./gradlew :Atlas-application:test --rerun-tasks \
  --tests 'com.atlas.ad.AdAttributionLoadTest' --console=plain | tee "$ATLAS_OUT/load.log"
./gradlew clean check --console=plain
```

## 위험·후속 작업

- `atlas.ad.event`와 `atlas.ad.conversion.value_micros`는 시도 중에도 증가할 수 있어 커밋 증거가 아니다. 추가한 지표 `atlas.ad.attribution.decision{path,outcome}`, `atlas.ad.attribution.lock`은 결과 확정 후 관측한다. `mixed`·`overflow`·`drift`는 1건부터 검토한다(추정). 로그와 트레이스에는 실행 ID, 처리 경로, 단계, 대기 시간, 후보 수만 남긴다. 원문 토큰과 구매자 ID, 주문 ID를 지표 라벨로 쓰지 않는다.
- 배포는 두 버전 모두 pause 가능한 호환 버전을 먼저 준비한다. 기존 버전이 정지를 지원하지 않으면 실험 환경의 새 요청 유입·작업자를 먼저 멈추고 진행 트랜잭션을 비운다. 전 노드 같은 모드 확인 후 재개한다. 롤백은 신규 전환 보류 → 원장·스냅숏 대조 → 구버전 읽기 복원 → 미처리 입력을 재검토한다. 과거 결함을 다시 만들 수 있는 다주문 쓰기는 안전한 경로가 확인되기 전까지 재개하지 않는다. 고객 환불 처리는 중단하지 않는다.
- 재기준 확인: 별도 작업의 후보별 트랜잭션 격리가 통합되면 `reconcileConversions`의 락 보유 범위와 예외 처리부터 다시 확인한다. 후보별 실패 격리는 다주문 합산을 해결하지 않는다. 그 경우 전체 롤백 대신 해당 입찰만 롤백되고 나머지 입찰이 진행되는지도 검증한다.
- 통합 순서: **#1338 → #1339 → #1340**. #1339는 `AdServingServiceImpl`의 보정 탐색만 바꾸고 이 문서의 A·B 테스트를 공유한다. #1340의 미마감 판정에는 혼합·미결 건과 실제 귀속일을 전달한다. 두 작업은 기준 측정부터 병렬 가능하다. #1334·#1337과 공유하는 스케줄러·DB에 부하를 동시에 주지 않는다.

## 추적과 완료 조건

- [D-266~268, D-276, D-279](../00-governance/decision-log.md): 상품·클릭 검증, 전환 가치, 환불과 일별 고정의 경계다. [ADR-0175](../02-decisions/adr/ADR-0175-ad-click-attribution-token-reconciliation.md)의 첫 항목 한계는 이후 [ADR-0183](../02-decisions/adr/ADR-0183-ad-conversion-refund-adjustment.md)에서 한 주문 내 합산으로 바뀌었다. [ADR-0186](../02-decisions/adr/ADR-0186-ad-dispute-allocation-and-daily-snapshot.md)의 잔액 상한과 마감은 유지한다.
- [EXP-198](../03-experiments/EXP-198-ad-click-token-reconciliation.md)은 서로 다른 토큰 두 건, [EXP-205](../03-experiments/EXP-205-ad-conversion-adjustment.md)는 한 항목의 순차 환불이다. 다주문 일치 증거가 아니다. [변경 증거 기준](../00-governance/change-evidence-standard.md)에 따라 기존 결과를 지우지 않는다.
- [ ] 양쪽 경로의 원본·항목·보정·일별 응답 비교표와 반례 실패 로그를 보관했다.
- [ ] 순서 역전·동률·재시도·롤백·만료·마감 후 재조회까지 회귀 시험 결과와 미처리 수를 공개했다.
- [ ] 과거 혼합/입력 부재를 구별했다. 접근 가능한 합성 데이터만 조사했다면 운영 건수는 미확인이라고 적었다.
- [ ] 정책 승인 및 비용 판정 뒤 `docs/02-decisions/adr/`의 다음 빈 번호를 통합 직전 확인해 선택·기각을 남기고 EXP-223에 전후 근거를 채웠다. [운영 가이드](../operations-guide.md)에 재개·격리 기준을 추가하고 [PR 양식](../../.github/PULL_REQUEST_TEMPLATE.md)의 변경·검증·한계와 연결했다.

## RDD 기록

**이력서 한 줄 초안:** 다주문 클릭에서 광고 매출과 환불의 귀속이 갈릴 위험 → 경로별 금액과 복수 주문 매핑 비용 비교 → 한 주문의 모든 적격 항목을 기준으로 통일 → 합성 경합에서 주문 불일치 0건·금액 차이 0원 목표(추정, 미측정).

1. 왜 최초 도착 요청이 아니라 잠금 뒤 보이는 결제 시각과 주문 ID를 선택 기준으로 삼았나?
2. 반복 구매 전체를 귀속해야 한다면 보정 한도와 감사 모델은 어떻게 바뀌나?
3. 항목 저장 뒤 응답만 유실되거나 더 이른 결제 주문이 나중에 보이면 어디까지 복구하고 무엇을 고정하나?
