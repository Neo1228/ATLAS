# 한 광고 클릭에 여러 주문이 연결될 때 전환과 환불의 귀속 일치

- 추적: Refs #1338, [Issue #1338](https://github.com/Neo1228/ATLAS/issues/1338), 난이도 상, 2026-12-16
- 기준: `main` `5d9d63ac27686c341274003c651ff2b2214ff9a0`
- 상태: ✓ 로컬 구현

기준 코드와 제안 설계를 보존하고 구현 내역을 덧붙였다. 로컬 빌드와 Docker 없는 테스트를 완료했다. DB 통합, 서버 기동, 장애 주입, 부하와 실측은 **실행하지 않음**. 합성 입력과 목표는 **추정**이며 관측 성과가 아니다.

## 목적

**한 클릭으로 여러 주문이 결제되면 매출에 더한 주문과 환불 때 뺀 주문이 어긋나 광고주 성과에 오차가 생길 위험이 있다.**

먼저 이 차이를 같은 주문 세트로 재현한다. 검증 대상은 전환 한 건의 주문과 귀속 항목, 손실 근거의 일치다. 광고비 대비 매출액(ROAS)의 분자가 대상이다. 실제 고객 환불이나 노출 과금이 잘못됐다고 추론하지 않는다.

- 성공 기준: 동일 후보 집합의 명시, 자동 주문과 항목 일치, 입찰당 전환 최대 1건과 적격 입력 처리 뒤 정확히 1건, 선택 외 항목, 누락 보정, 중복 보정 0건
- 보존 기준: 원 전환과 항목 합 차이 0 micro-won, 과거 원 전환·확정 마감값 변경 0건
- 범위 밖(Non-goals): 반복 구매 가치 합산, 광고비, 결제, 환불 원장 재계산, 다중 판매자 분쟁 배분 정책 변경, 과거 행 수정, 이메일, 알림, 실서비스 부하, #1339의 이력 탐색 최적화, #1340의 마감 제어
- 첫 검증: 기존 단일 주문 테스트와 `AdServingIntegrationTest`의 **A, B 동시 조회** 반례 비교. 두 경로의 차이가 아닌 다른 원인으로 보이면 새 표, 락 추가보다 그 원인부터 확인

## 근거와 설계

### 사실(Fact): 기준 커밋에서 조회 경로가 갈라지는 지점

아래 경로는 저장소 루트 기준이다. `AD` = `Atlas-ad/src/main/java/com/atlas/ad`, `ORD` = `Atlas-order/src/main/java/com/atlas/order`, `APP` = `Atlas-application/src/main/java/com/atlas/application`, `IT` = `Atlas-application/src/test/java/com/atlas`, `RES` = `Atlas-application/src/main/resources`다.

| 근거 | 현재 계약과 차이 |
|---|---|
| [AdServingServiceImpl](../../Atlas-ad/src/main/java/com/atlas/ad/service/impl/AdServingServiceImpl.java) 420–475, 501–582, 632–643 | `collectEventInTransaction`의 지정 주문 해시 계산, 동일 ID 검사 뒤 `resolveConversion(..., true)`의 예약 잠금과 재계산, 명시 등록의 `occurredAt`과 마지막 클릭 대조 |
| [OrderAttributionRepository](../../Atlas-order/src/main/java/com/atlas/order/repository/OrderAttributionRepository.java) 26–63 | `findPaidByTokens`의 200개 단위 조회와 Java UUID 자연순 재정렬, `o.updated_at AS paid_at` 사용. `findPaidByOrderId`의 단일 주문 제한, [V56](../../Atlas-application/src/main/resources/db/migration/V56__order_item_attribution_token_index.sql)의 일반 부분 인덱스, [V59](../../Atlas-application/src/main/resources/db/migration/V59__ad_bid_attribution_token_concurrent_unique.sql)의 예약 토큰 유일성 |
| `AD/service/impl/AdServingServiceImpl.java` 672–756, [AdBidRepository](../../Atlas-ad/src/main/java/com/atlas/ad/repository/AdBidRepository.java) `findConversionCandidates` | `reconcileConversions`의 단일 트랜잭션 내 전 페이지 순회, 귀속 창 내 `paidAt` 기준 다주문 합산, 잠금 전 `matched`에서 첫 주문 ID·시각과 전체 항목 저장, 미래 클릭과 `conversion_closed_at` 예약 제외 |
| `AD/service/impl/AdServingServiceImpl.java` 796–882, [OrderServiceImpl](../../Atlas-order/src/main/java/com/atlas/order/service/impl/OrderServiceImpl.java) 656–746 | `reconcileAdjustmentsFor`의 단일 주문 손실 조회와 스냅숏 항목 차감, 완료 환불 뒤 잔액 기준 분쟁·역전 배분, `backfillConversionItems`의 단일 주문 조회 |
| [V62](../../Atlas-application/src/main/resources/db/migration/V62__ad_conversion_adjustment.sql), [V65](../../Atlas-application/src/main/resources/db/migration/V65__ad_conversion_daily_snapshot.sql) | 전환 부분 유일 인덱스, 원 전환 변경 거부, 항목 복합 PK와 양수 제약, 보정 키·출처 유일성, 일별 마감 불변. `ad_conversion_item`의 동일 주문 소속 제약 미포함 |
| [AdServingIntegrationTest](../../Atlas-application/src/test/java/com/atlas/ad/AdServingIntegrationTest.java) 238–345, 374–603 | 명시는 주문 뒤 클릭, 자동은 클릭 뒤 주문. 기존 테스트 입력을 그대로 두고 결제 시각을 공통 검사할 때 정상 사례 기대값과 충돌 가능성 |

### 가정(Assumption) → 반증 방법

| 가정과 근거 | 검증과 기각 조건 |
|---|---|
| H1: 주문별 합산 제한 부재로 같은 토큰의 A와 B가 보일 때 자동 경로만 과대 집계 | 동일 입력의 A 명시, B 명시, 자동에서 `order_id`, 항목 집합, 금액, 차감 출처 비교. 적격 주문 둘이 실제 반환돼도 경로별 차이가 없으면 H1 기각과 호출 시각, SQL 재확인 |
| H2: 예약 락은 주문 커밋을 막지 않으므로 잠금 전 읽은 항목의 노후 가능성 | 다른 연결의 예약 락 보유 중 첫 조회 뒤 더 이른 A 커밋, 해제 뒤 A 선택 확인. 실제 동기화 지점 미확인 회차는 재현 표본 제외 |
| H3: 중복 방지 목적의 잠금 뒤 재조회 비용 감수 가능성 | 토큰당 주문 1, 2, 20건과 무매칭의 SQL 수, 보유 시간, p95 비교. 비용 한도 초과 시 페이지 조회는 존재 확인에 한정, 잠금 후 결정용 재조회 유지 |

### 미결(Open question)과 진행 기본값

**반복 구매 인정 범위.** 승인 전에는 [FR-028~030](../01-requirements/requirements-index.md)의 입찰당 한 건과 [ADR-0183](../02-decisions/adr/ADR-0183-ad-conversion-refund-adjustment.md)의 한 주문 합산을 따른다. 여러 주문을 모두 귀속해야 한다면 이 설계는 기각한다.

**결제 시각의 불변성.** `ORD/persistence/entity/PurchaseOrder.java`의 `updateState`는 `purchase_order.updated_at`을 갱신한다. PAID 뒤 환불, 배송 및 운영 복구 전후 값을 대조하고, 값이 바뀐다면 불변 시각을 정하기 전까지 자동 전환을 보류한다.

**명시 경로 시각과 과거 혼합 행의 처리 권한.** 아래 안은 정책 후보로 기존 사업 지표를 고쳐 쓰지 않는다. 명시 요청의 주문이 선택 결과와 다르면 요청을 거절한다.

### 대안과 선택

| 방법 | 장점 | 비용·결론 |
|---|---|---|
| 한 입찰에 한 주문, 그 주문의 일치 항목 전부 | 전환과 보정의 주문 ID 일치, 기존 스키마 재사용 | 예약 잠금 뒤 재조회와 명시 거절 증가 위험, **후보** |
| 여러 주문 전체를 귀속 | 반복 구매 합산 | 다대다 연결, 주문별 손실 상한, 이관·감사 비용, 요구 확인 전 보류 |
| 첫 항목 또는 먼저 온 요청만 선택 | 변경 범위 최소 | 같은 주문의 두 번째 상품 누락과 요청 순서 의존, 기각 |

## 시각화

`C`는 결정에 사용한 마지막 클릭이다. 같은 트랜잭션이라도 광고 예약과 주문 전체를 같은 시점에 읽는 것은 아니다. **예약 락 이후의 주문 조회에서 보인 집합**을 기준으로 정하고, 이후 커밋은 재선택 근거로 쓰지 않는다.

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

### 1. 광고 통합 시험 입력

`IT/ad/AdServingIntegrationTest.java`: 기존 `createCampaign`, `paidOrder`, `insertRefund`, `insertProviderLoss`를 확장한다. 시각·주문 UUID를 주입하고 두 번째 SKU를 같은 상품에 등록한다. 서로 다른 판매자는 다른 주문으로 만들고 `buyer_checkout.total_won`도 실제 합과 맞춘다. 기존 `conversionRequiresClickPaidMatchingOrderAndIsOncePerBid`의 정상 입력은 클릭 후 결제로 보정하고, 클릭 전 결제는 별도 거절 사례로 남긴다. 기존 통과를 지우지 말고 변경 전 결과를 보관한다.

### 2. 공통 주문 선택

`AD/service/impl/AdServingServiceImpl.java`: `ConversionAttribution`에 선택한 결제 기준 시각을 더한다. 두 경로가 공통으로 호출하는 순수 함수 `selectAttribution`(제안)에 예약의 토큰, 판매자, 소재, C, 창, 후보 목록을 넘긴다. `sellerId`와 토큰 일치, `productId` 일치 **또는** `landingSkuId` 일치, `C <= paidAt <= C + window`를 모두 만족하고 결정 시각보다 미래가 아닌 항목만 유지한다. `paidAt` 오름차순, 동률은 `UUID.toString()`의 소문자 고정 길이 사전순으로 고른다. Java UUID 자연순을 암묵적으로 쓰지 않는다. 가장 앞선 주문 ID만 남기고 항목 ID 중복, 상이한 가격은 오류로 중단한다. 항목별 `Math.multiplyExact(lineTotalWon, 1_000_000L)`와 `Math.addExact`로 합산한다. 0 이하, 오버플로는 신규 기록 없이 격리한다.

### 3. 재전송용 저장 해시

`AD/repository/AdEventRepository.java`: 기존 `findEventPayloadHash` 외에 전환 재시도용 `event_type, bid_id, order_id, value_micros, payload_hash, received_at`을 한 번에 읽는 계약을 추가한다. 반환형은 `AD/persistence/projection/AdProjections.java`에 둔다. 같은 이벤트는 신규 후보 조회보다 먼저 **저장 금액으로 기존 해시 형식을 재현**한다. 고정 `occurredAt`과 주문 ID가 같으면 성공 응답의 `duplicate=true`, 다르면 충돌이다.

시각 생략 요청은 첫 수신 시각을 쓰는 기존 정책 때문에 저장 정밀도 손실이 가능하다. 신규 처리부터 생략 시 해시 입력에 고정 표식과 버전을 쓰고, 기존 행은 원본 해시가 일치할 때만 중복을 인정한다. 불분명한 기존 요청을 성공으로 간주하지 않는다.

### 4. 예약 잠금과 최신 클릭

`collectEventInTransaction`과 `reconcileConversions`: 예약 `findReservationForUpdate` 후 중복과 전환 존재 여부부터 재검사한다. 클릭 기록도 같은 예약을 먼저 잠그도록 `CLICK` 분기를 맞춰 최신 클릭이 확정 도중 바뀌지 않게 한다. `findLatestClickAt`에 결정 시각 상한을 전달한다. `ORD/service/OrderService.java`의 `findPaidAttributions(List.of(token))`으로 재조회하여 공통 함수에 넘긴다. 잠금 전 페이지 결과는 후보 힌트일 뿐이다. 비어 있고 창이 만료된 후보도 락 안에서 클릭, 주문을 다시 보아 정말 없을 때만 닫는다. `AD/repository/AdBidRepository.java`의 최종 조회는 `conversion_closed_at`도 확인한다. 만료로 이미 닫힌 예약에 도착한 입력은 별도 계수, 검토하고 자동 재개하지 않는다.

### 5. 명시 전환 API 응답

명시 `POST /api/ad/events`는 [AdServingController](../../Atlas-application/src/main/java/com/atlas/application/controller/ad/AdServingController.java)와 [GlobalExceptionHandler](../../Atlas-application/src/main/java/com/atlas/application/exception/GlobalExceptionHandler.java)의 응답을 유지한다. `orderId` 누락, 형식 오류, 존재하지 않는 주문은 400 `INVALID_REQUEST`, 비적격, 선택 불일치, 이미 다른 전환은 409 `AD_CONFLICT`, 신규, 동일 재시도는 200이다. 거절 응답에 선택된 타인의 ID는 넣지 않는다.

요청 시각도 기존 창을 통과해야 한다. 토큰이 있는 경우 저장 `ad_event.occurred_at`은 양쪽 모두 선택 주문 `paidAt`으로 통일하는 안을 별도 검토한다. 해시 입력의 요청 시각과 실적 귀속일은 다르다. 기존 null 토큰은 **명시 경로에서만** 양쪽 null, 지정 주문 범위, 이전 요청 시각 계약을 보존한다. 토큰 없는 전체 주문 조회는 하지 않는다.

### 6. 전환과 항목의 원자적 저장

선택된 이벤트와 `AD/repository/AdConversionAdjustmentRepository.java`의 `insertItem`을 한 트랜잭션에 넣는다. `insertEvent`의 `ON CONFLICT (event_id)`는 이벤트 ID가 다른 동일 입찰 경쟁을 막지 못한다. 락 아래 존재 검사가 주 방어, V62가 마지막 방어다. 항목 중간 실패 시 전체 롤백 후 **새 트랜잭션**에서 다시 조회한다.

자동 경로의 한 주기 전체 롤백 경계는 첫 실험에서 유지하고 잠금 비용을 측정한다. 긴 대기가 재현될 때만 예약별 트랜잭션 분리를 별도 비교한다.

### 7. 별도 보정과 과거 자료 감사

보정은 기존 `findAttributionRefunds`, `findAttributionLosses`를 쓴다. 저장 주문과 스냅숏 소속이 다르거나 항목 합계가 다른 과거 행은 자동 재작성하지 않는다. 읽기 전용 대조로 `MIXED`, `NO_ITEMS`, `NO_SOURCE`, `VALUE_MISMATCH`를 분리한다. `ad_event`와 `ad_conversion_item`을 광고 저장소에서 읽고 해당 주문 항목은 주문 서비스로 읽어 대조한다. 소속 확인이 불가능하면 혼합으로 확정하지 않는다. 테스트에서만 원시 주문, 이벤트를 별도 조회하여 운영 코드와 독립 비교한다.

### 8. 설정으로 신규 전환 정지

스키마, 마이그레이션, 공개 DTO, 의존성 추가 없음. 새 경로 비활성화는 `RES/application.yml`과 `AD/config/AdProperties.java`에 제안하는 `atlas.ad.attribution-mode=legacy|single-order|pause`를 사용한다. 기본값 legacy, pause에서는 기존 재전송 조회만 유지하고 신규 귀속, 후보 만료만 보류한다. 신규 명시 요청은 재시도 가능 응답으로 구분하도록 `AD/exception/AdException.java`와 `APP/exception/GlobalExceptionHandler.java`에 전용 503 매핑을 추가한다. 일반 `EVENT_CONFLICT`의 409를 바꾸지 않는다. 불명확한 값은 시작 시 거부한다.

## 구현 내역과 계획 대비 조정

| 변경 | 반영 내용 |
|---|---|
| 선택과 쓰기 | `AdServingServiceImpl`의 `collectConversion`과 `reconcileSingleOrder`가 `selectAttribution` 공유. 예약 잠금 뒤 주문 재조회, 선택한 주문의 결제 기준 시각과 항목 고정 |
| 클릭과 재전송 | 클릭도 같은 예약 잠금 사용. 기존 해시와 저장 금액으로 재전송 확인 후 신규 조회, 새 요청의 시각 생략은 버전 표식 사용 |
| 출처 감사 | `AdServingService.auditConversionAttribution`에서 소유 모듈 조회 계약으로 과거 자료를 읽기 전용 분류. 이전에 확정한 손실 배분과 후발 환불의 충돌은 `ALLOCATION_DRIFT` 보류 |
| 설정 | `ATLAS_AD_ATTRIBUTION_MODE`의 `application.yml`, `.env.example`, `compose.yaml` 연결. 정책 승인 전 기본값 `legacy`와 운영용 `pause` 보존. 귀속 정지와 일별 마감 정지 분리 |
| 호환 | 명시 요청의 주문 번호 누락, 오류 400과 기존 모드의 금액 오버플로 400. 성공, 재전송 200, 새 경로의 적격성 불일치 409, 정지 상태의 새 전환 503 |
| 저장 계약 | 기존 migration, DTO, 결제 원장, 확정 스냅숏 유지. 후보, 정지 모드에서 근거 없는 과거 항목 복원, 자동 재배분 금지 |
| 시험 입력 | `AdAttributionFixture`의 주문·손실 입력 공유. 기존 통합 시험의 30,000원 반례와 [EXP-223](../03-experiments/EXP-223-ad-multi-order-attribution.md)의 25,000원 + 7,000원 비교 |

자동 전환은 #1346의 후보별 트랜잭션을 유지한다. 실패한 후보의 이벤트와 항목만 함께 롤백하고 다음 후보를 대조한다. `purchase_order.updated_at`은 결제 성공 전용 시각이 아니므로 운영 변경 이력을 대조하기 전에 기본값을 바꾸지 않는다. 실험은 계측이 같은 바이너리의 두 모드를 비교하며 외부 결제와 빈도 제한은 범위 밖이다. 실제 중단·복구 순서는 [운영 가이드](../operations-guide.md)에 정리했다.

### 확인한 검증과 남은 검증

- 통과: JDK 25.0.5.1에서 광고 단위 테스트 9건과 Docker 없는 모듈·설정 테스트 37건, bootJar, 테스트 코드 컴파일, Checkstyle과 Compose 설정 대조
- 통합: 저장소 잠금 확보 뒤 PostgreSQL 18.6·Redis 7.4 통합 시험 41건 통과. 경합, 잠금 초과, 두 번째 항목 쓰기 실패, 앱 컨텍스트 재생성 포함
- 관측: 실제 Grafana와 PostgreSQL 대조 1회. 주문 A의 원 전환 25,000원, 차감 전표 3개, 순액 12,000원, 주문 B 차감 전표 0개
- 미실행: 사전 등록 부하 비교, 운영 스택 재기동과 장애 주입, 운영 자료 대조

[EXP-223 로컬 검증 결과](../03-experiments/EXP-223-ad-multi-order-attribution.md#로컬-검증-결과)에 실행 명령과 종료코드를 기록했다. ADR과 기본값은 운영 결제 시각과 정책, 부하 비용을 확인한 뒤 결정한다.

### 후속 브랜치 통합 기준

| 브랜치 | 연결·충돌 지점 | 통합 기준 |
|---|---|---|
| #1339 | `reconcileConversionAdjustments`의 탐색, 배치, 공통 보정 시험 | 기준선과 후보 모두 `inspectAttribution` 보류 경로 유지. 보류를 완료나 재적용으로 세지 않고, 재탐색 시 동일 주문, 항목의 근거 재확인 |
| #1340 | `AdBidRepository`, `AdConversionAdjustmentRepository`, `AdServingService`, `AdServingServiceImpl`의 전환, 보정, 공용 통합 시험 | 자동 전환의 잠금 뒤 선택, 재조회와 `reconcileForClose`의 `CloseReport`를 함께 유지. 커밋이 끝난 전환, 보정만 `requestAudit` 통지 |
| 공통 문서 | 운영 가이드, 트래픽 감사 JSONL, 생성 인벤토리 | 각 EXP 행 합집합 뒤 인벤토리 생성기 재실행. 하나의 브랜치 내용으로 덮어쓸 때 다른 실험 근거 유실 |

`auditConversionAttribution`은 전 이력의 분류별 개수만 반환한다. 날짜별 마감 근거는 `reconcileForClose`에서 함께 처리한 후보·보정의 캠페인과 문제 범위로 남겨야 한다. 이미 기록한 전환의 보류는 `candidate.convertedAt()`의 UTC 날짜, 전환 시각을 아직 정하지 못한 후보는 잠금 안에서 확인한 클릭과 귀속 창의 날짜 범위에 연결한다. 신규 입력을 중지한 `pause`를 빈 성공 회차로 보고하면 전날 마감이 잘못될 위험이 있다. 통합 시에는 마감 보류를 별도로 표시한다.

- 마감 사유 매핑: `MIXED`·`VALUE_MISMATCH` → `ITEM_MISMATCH`, `NO_ITEMS` → `BACKFILL_MISSING`, `NO_SOURCE` → `SOURCE_MISSING`, `ALLOCATION_DRIFT` → `ADJUSTMENT_MISMATCH`
- 통합 회귀: 날짜가 다른 명시 요청·결제, 혼합 기록과 출처 미확인, 뒤늦은 환불, `pause`, 주기 롤백 각각에서 해당 기간 마감 보류, 확정 스냅숏 불변, 커밋되지 않은 전환의 통지 0건

## 검증

### 고정 입력과 독립 판정식

아래 값은 모두 **추정 실험 조건**이다. UTC `2026-12-01T00:00:00Z`를 C로 정하고 Clock과 SQL 시각을 맞춘다. 예산을 예약한 뒤 WON, IMPRESSION, CLICK 순으로 접수하고 과금 1원을 확인한다.

A는 C+1초에 같은 상품의 두 SKU(수량 2 × 10,000원, 수량 1 × 5,000원)를 산다. B는 C+2초에 7,000원, 다른 판매자 D의 주문 가치는 8,000원이다. 같은 토큰에 연결하되 checkout은 분리하고 할인은 기본 0원으로 둔다. 경로마다 논리 입력은 같고 입찰은 별개다. ID를 그대로 재사용할 때는 독립 DB로 분리한다.

- 독립 기대값: A의 25,000,000,000 micro-won과 항목 2개, B·D 귀속 0건. 기존 자동 합 32,000원은 **추정**
- 보정 기대값: A의 첫 SKU 1개 환불 후 15,000원. 확정 분쟁 3,000원을 잔액 10,000:5,000에 2,000원·1,000원으로 배분한 뒤 12,000원
전환별 `gross = Σ(수량 × 단가 − 항목 할인) × 10⁶`, `net = gross + Σdelta`다. `0 ≤ net ≤ gross`를 지키고 `net > 0`일 때만 1건으로 센다.

독립 기대표는 테스트 데이터와 손실 입력으로 만든다. `ad_conversion_item`과 보정 행을 다시 합친 값만 기대값으로 삼지 않는다. 순액이 같아도 맞지 않는 주문, 항목 또는 출처가 있으면 실패다.
`GET /api/sellers/{sellerId}/ad-campaigns/{campaignId}/stats`에서 마감 전 지정 UTC 날짜를 조회한다. `AdCampaignServiceImpl.statsResponse` 기준 지출 0이면 ROAS 0, 아니면 소수 6자리 HALF_UP이다. 마감 후에는 원본과 후발 차이를 따로 검증한다.

### 테스트 행렬

| 유형 | 입력·실행 순서 | 기대 결과와 볼 값 |
|---|---|---|
| 정상, 반례 | A만, A+B+D, B만의 독립 세트에서 각각 A 명시, B 명시, 자동 실행 | 선택 주문만 수용. A+B+D에서 B 명시 409와 신규 행 0건, 항목 ID 집합과 원금, 전환 수와 ROAS 대조 |
| 동률 | 같은 시각, UUID 앞 8자리 `7fffffff`와 `80000000`, 나머지 동일. 반환 배열을 역전 | SQL·Java 순서와 무관한 사전순 앞 주문 선택 |
| 경계 | C−1µs, C, C+604800000ms, 종료+1µs. 요청 시각과 결제 시각을 각각 이동. 클릭 없음, 미래 클릭, 후속 클릭도 분리 | 양끝 포함, 바깥, 무클릭 신규 전환 0건. 미종료 예약의 늦은 대조는 적격 결제 수용. 자정 경계의 저장 귀속일 검증 |
| 중복, 경합 | 별도 연결 2개로 A 명시와 자동을 barrier에서 동시에 실행. 같은 ID, 같은 시각, 다른 주문, 다른 이벤트 ID로 재전송 | 전환 1건, 스냅숏 2건, 과금 1건. 먼저 기록된 이벤트의 동일 재시도만 duplicate, 자동 선점 뒤 다른 ID 요청 409 |
| 순서 역전 | B만 커밋 → 예약 락 대기 중 A 커밋 → 해제. 별도로 B 확정 후 과거 시각 A 도착 | 대기 중 앞선 A가 커밋되면 A, B 확정 뒤면 B 유지. 늦은 A 환불의 B 차감 0건, 실제 커밋 순서·선택 시점 기록 |
| 환불·분쟁 | B 전액 환불 → A PENDING → COMPLETED → HOLD → POSTED → 재실행. 별도 회차에 손실 도착 순서 역전 | 기본 순액 25,000 → 15,000 → 12,000원, B 관련 차감 0원. 순서 역전 시 출처별 현재 배분과 확정 전표 비교, 차이 발생 시 별도 정책 승인 전 격리 |
| 실패, 재기동 | 두 번째 항목 INSERT에 테스트 전용 오류 주입. 별도 연결이 예약 락 보유, 시험 `lock_timeout=500ms`. 커밋 직후 응답도 유실 | 롤백 시 이벤트, 항목 모두 0건, 새 트랜잭션 재시도 후 한 세트. 응답 유실 시 중복 응답만 반환, 재기동 시 DB 유지와 앱 컨텍스트 재생성 |
| 과거·청구 경계 | null/null 명시, 한쪽만 null, 기존 혼합, 스냅숏 없는 레거시, 이미 마감, 1원 할인 나머지, long 곱셈 범위 초과 | 레거시 계약 유지, 혼합 행 읽기 전용 분류, 마감 행 해시 불변, 오버플로 오류와 부분 저장 0건 |
| 재배포, 부하 | 기존 버전만 쓰는 단계 → 신규 쓰기 정지 → 전 노드 후보 전환. 무매칭 200개 뒤 적격 1개, 주문 밀도별 입력 반복 | 구버전, 신버전 혼용 기록과 다음 페이지 적격 누락 0건, 대기, 조회, 완료 수와 격리 건수 기록 |

경합 시험은 `CountDownLatch`로 두 연결을 맞추고 `pg_stat_activity`의 차단 관계로 실제 대기를 확인한다. 임의 sleep으로 순서를 가정하지 않는다. 미완료 Future는 실패로 남긴다. 오류 주입은 전용 Testcontainers DB와 시험 대역에서만 한다.

### 측정 조건과 판정

- 기준선 A의 기존 자동 다주문 합산, 후보 B의 잠금 뒤 단일 주문 선택, 공통 계측과 재전송 경로
- 시험 환경: JDK 25, PostgreSQL 18.6, Hikari 최대 32, 자동 스케줄링 비활성. 기존 통합 시험에 Redis 7.4 사용
- 환경 변수 통제: 기존 150ms 예약 기한과 분리한 고정 Clock 및 두 조건의 동일 설정, 호스트와 컨테이너 CPU/메모리 한도 및 캐시·GC 기록
- **추정** 표본: 조건당 100건 웜업 제외, 밀도별 1,000입찰, 경합 순서별 100회, A/B와 B/A 교대 4쌍, 한 번에 8개와 단일 연결 분리
- 원자료: 입력 해시, 순서, 쿼리 수, 락 대기, 완료 p50/p95/p99, 실패·미완료. 회차 p95와 쌍별 차이 기록

금액 또는 출처 오류, 예상 밖 5xx가 한 건이라도 있으면 채택을 보류한다. 단일 주문의 후보 p95가 기준선 대비 20% 넘는 쌍이 4쌍 중 3쌍 이상이면 비용 경보로 보는 추정 기준이다.

[AdEventRepository](../../Atlas-ad/src/main/java/com/atlas/ad/repository/AdEventRepository.java) 및 주문 조회의 `EXPLAIN (ANALYZE, BUFFERS)`를 따로 확인해 재판정한다. 이 합성 실험에서 운영 발생률을 추산하지 않는다.

### 실행 명령과 산출물

해당 worktree 루트에서 실행한다. 아래 기준선 명령은 현재 존재하는 클래스만 대상으로 한다. Docker는 로컬 전용이다. Colima는 [README](../../README.md)의 현재 context 소켓을 따른다. Testcontainers 기동 직전에 저장소 실험 잠금과 `measure-lock.sh guard <tag>` 종료코드 0을 확인한다.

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
source load-tests/lib/atlas-local.sh
export ATLAS_OUT="$ATLAS_LOCAL/out/issue-1338/$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$ATLAS_OUT"
git rev-parse HEAD > "$ATLAS_OUT/revision.txt"
./gradlew :Atlas-application:bootJar :Atlas-ad:check --console=plain
./gradlew :Atlas-application:test --rerun-tasks --console=plain \
  --tests 'com.atlas.ad.AdServingIntegrationTest' \
  --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.ModularDataOwnershipTest' \
  --tests 'com.atlas.PackageLayoutRulesTest' | tee "$ATLAS_OUT/baseline.log"
```

추가한 시험: `Atlas-ad/src/test/java/com/atlas/ad/service/impl/AdAttributionSelectionTest.java`는 순수 선택, 동률 검증, `IT/ad/AdAttributionRaceIntegrationTest.java`는 실제 락과 실패, `IT/ad/AdAttributionLoadTest.java`는 환경 변수로 켜는 합성 부하 전용이다. `ATLAS_OUT`에 `cases.csv`, `timings.csv`, `summary.csv`, `pairs.csv`를 쓴다. 부하 클래스 자체가 양쪽 모드와 순서를 바꾸고 조건별로 새 DB를 준비한다. 기존 `load-tests/ad-bid-load.js`는 전환, 환불 부하 대용으로 쓰지 않는다.

```bash
./gradlew :Atlas-ad:test --tests 'com.atlas.ad.service.impl.AdAttributionSelectionTest' --rerun-tasks
./gradlew :Atlas-application:test --rerun-tasks --tests 'com.atlas.ad.AdServingIntegrationTest' \
  --tests 'com.atlas.ad.AdAttributionRaceIntegrationTest' --console=plain | tee "$ATLAS_OUT/integration.log"
ATLAS_1338_LOAD=1 ./gradlew :Atlas-application:test --rerun-tasks \
  --tests 'com.atlas.ad.AdAttributionLoadTest' --console=plain | tee "$ATLAS_OUT/load.log"
./gradlew clean check --console=plain
```

## 위험·후속 작업

- 시도 지표: `atlas.ad.event`, `atlas.ad.conversion.value_micros`. 커밋 여부와 별도 집계
- 최종 판정 지표: `atlas.ad.attribution.decision{path,outcome}`, `atlas.ad.attribution.lock`. `mixed`, `overflow`, `drift` 1건부터 검토(추정 기준)
- 로그·트레이스: 실행 ID, 경로, 단계, 잠금 대기, 후보 수 중심. 원문 토큰, 구매자 ID, 주문 ID 라벨 제외

두 버전이 모두 `pause`를 지원하기 전에는 실험 환경의 신규 유입과 작업자를 차단하고 진행 중인 트랜잭션을 비운다. 복구는 신규 전환 보류, 원장과 스냅숏 대조, 구버전 읽기 복원, 미처리 입력 검토 순서다. 안전한 쓰기 경로를 확인하기 전에는 다주문 쓰기를 재개하지 않는다. 고객 환불은 계속 진행한다.

`reconcileConversions`가 입찰 하나의 이벤트와 항목을 같은 트랜잭션에 쓴다. 롤백된 입찰 뒤에 이어지는 다른 입찰의 커밋을 [통합 시험](../../Atlas-application/src/test/java/com/atlas/ad/AdAttributionRaceIntegrationTest.java)에서 검증하도록 했다. 후보별 실패 격리만으로 기존 모드의 다주문 합산 문제는 해결되지 않는다.

- 통합 순서: **#1338 → #1339 → #1340**
- 공통 검증: #1339와 A, B 회귀 시험 공유, #1340에 혼합, 미해결 건과 실제 귀속일 전달, 기준선 측정 병렬 준비
- 부하 분리: #1334, #1337과 공유하는 스케줄러, DB의 동시 실험 금지

## 추적과 완료 조건

- 결정 근거: [D-266~268, D-276, D-279](../00-governance/decision-log.md)의 상품·클릭 검증, 전환 가치, 환불 및 일별 마감
- 관련 ADR: [ADR-0175](../02-decisions/adr/ADR-0175-ad-click-attribution-token-reconciliation.md)의 첫 항목 한계를 [ADR-0183](../02-decisions/adr/ADR-0183-ad-conversion-refund-adjustment.md)의 한 주문 합계로 확장, [ADR-0186](../02-decisions/adr/ADR-0186-ad-dispute-allocation-and-daily-snapshot.md)의 잔액 상한과 마감 유지
- 기존 시험 범위: [EXP-198](../03-experiments/EXP-198-ad-click-token-reconciliation.md)의 서로 다른 토큰 두 건, [EXP-205](../03-experiments/EXP-205-ad-conversion-adjustment.md)의 한 항목 순차 환불. [변경 증거 기준](../00-governance/change-evidence-standard.md)에 따라 기존 결과 보존

- [ ] 두 경로의 원본, 항목, 보정, 일별 응답 대조표 및 반례 실패 로그
- [ ] 순서 역전, 동률, 재시도, 롤백, 만료, 마감 후 재조회 결과와 미처리 수
- [ ] 과거 혼합과 입력 부재 구분, 합성 자료와 운영 건수 분리
- [ ] 정책·비용 판정 후 `docs/02-decisions/adr/` 번호 확인과 결정 기록, EXP-223 전후 근거, [운영 가이드](../operations-guide.md) 및 [PR 양식](../../.github/PULL_REQUEST_TEMPLATE.md) 연결

## RDD 기록

**이력서 한 줄 초안:** 다주문 클릭에서 광고 매출과 환불의 귀속이 갈릴 위험을 확인한 뒤 경로별 금액과 복수 주문 연결 비용을 비교해 한 주문의 적격 항목으로 통일. 합성 경합의 주문 불일치 0건·금액 차이 0원 목표(추정, 미측정)

1. 왜 최초 도착 요청이 아니라 잠금 뒤 보이는 결제 시각과 주문 ID를 선택 기준으로 삼았나?
2. 반복 구매 전체를 귀속해야 한다면 보정 한도와 감사 모델은 어떻게 바뀌나?
3. 항목 저장 뒤 응답만 유실되거나 더 이른 결제 주문이 나중에 보이면 어디까지 복구하고 무엇을 고정하나?
