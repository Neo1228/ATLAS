# ADR-0117: SKU 미결제 보유 예산

- 상태: Accepted(에이전트 결정)
  - 지시: 사용자 "남은 한계를 근거가 있으면 닫는다, 스스로 고른다"
  - 가정: 기본값 15분, 2시간
- 날짜: 2026-11-30
- 관련 결정: [ADR-0113](ADR-0113-buyer-checkout-hold-limits.md) 결정 6(만료 쿨다운), [ADR-0115](ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md) 3절(취소 보유 합), [ADR-0088](ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md)(캠페인 queue live ticket 상한)
- 근거: 이슈 [#783](https://github.com/Neo1228/ATLAS/issues/783), [EXP-127](../../03-experiments/EXP-127-multi-account-low-stock-hoarding-mitigations.md), 회귀 시험 `CheckoutBuyerHoldLimitIntegrationTest.accountsTakingTurnsCannotKeepALowStockSkuHeldButOtherBuyersStillCan`, D-203

## 문제

- 원 제목: 재고가 적은 SKU의 미결제 보유 시간을 SKU마다 재고 대비 예산으로 계산
- 원 제목 후단: 예산 초과 시 그 SKU를 결제하지 않고 놓은 계정의 새 hold 차단
- 기존 통제: ADR-0113 결정 6(만료 쿨다운 30분), ADR-0115 3절(취소 보유 합 5분), Buyer 식별자마다 개별 적용
- 남은 구멍: 쿨다운 30분 + window 10분 = 40분
  - 계정 4개가 window 하나씩 교대하며 재고 전부 점유, 결제 미이행
  - 네 번째 계정이 놓는 순간 첫 계정의 쿨다운 종료, 재점유 성립
- 관측 근거 #750(main, 시간 1/10 축소)
  - 일반 구매자: 6분 동안 hold 11번, `INSUFFICIENT_STOCK` 277번
- ADR-0113 "결과": 식별자 발급 통제 밖의 남은 노출로 분류, 캠페인 queue 권장
- 계정 비용: 로그인은 이미 이메일 확인 요구(`AccountRepository.findAccount`) → 계정 하나 = 이메일 주소 하나

## 결정

1. **SKU마다 결제 없이 끝난 hold 보유량을 모든 Buyer에 걸쳐 합산**
   - 대상: 지난 `atlas.checkout-buyer-limit.sku-hold-budget-window`(기본 `PT2H`) 안에 만료(만료 sweep 전 RESERVED 포함) 또는 취소된 checkout
   - 값: 그 Seller·SKU를 잡은 `수량 × 보유 초` 합
   - 보유 시간: 만료면 window 끝까지(`checkout_expires_at − created_at`), 취소면 취소 시각까지
2. **예산은 재고 대비**
   - 초과 조건: 합 ≥ `재고 × atlas.checkout-buyer-limit.sku-hold-budget`(기본 `PT15M`)
   - 재고 정의: 지금 판매 가능 수량(로컬 `inventory_pool.available`, 원격 예약 모드면 이미 조회한 location별 가용 수량 합) + checkout이 지금 잡은 수량
   - 예시(재고·분): 재고 5개 SKU는 75, 재고 100개 SKU는 1500
     - 결과: 같은 계정 돌리기도 재고가 많은 SKU에서는 예산 미달
3. **예산 초과 SKU에서는 결제 없이 놓은 Buyer의 새 hold를 409 `CONFLICT`로 차단**
   - 차단 대상: 그 구간 안에 그 SKU의 hold를 결제하지 않고 놓은 Buyer
   - "놓았다" 계기: Buyer별 쿨다운과 동일(만료 한 번 또는 취소한 hold들의 보유 합 ≥ `cancelled-hold-budget` 5분)
   - 예외: 처음 사는 Buyer, 짧게 취소한 Buyer
   - 확인 시점: 같은 cart 잠금 아래에서 재고·쿠폰 변경 전
   - 같은 Idempotency-Key 재시도: 그보다 먼저 기존 checkout 반환
4. **SKU 합은 놓은 Buyer에게만 계산**
   - 선행 질의: 새 질의 `findSkusLeftUnpaidSince`(Buyer 범위, 기존 쿨다운 질의와 같은 인덱스), 결과가 비면 SKU 질의 생략
     - 효과: 대부분의 checkout은 질의 하나만 추가
   - SKU 질의 `findSkuHoldUsage`: V20 인덱스 `order_item (seller_id, sku_id, order_id)` 사용
     - order_id: 생성 시각을 앞 48비트에 담은 UUIDv7(`@UuidGenerator VERSION_7`)
     - 읽기 하한: `구간 시작 − window`에 해당하는 UUID → 오래 팔린 SKU 이력 미조회
   - 전제 기록 위치: 기대는 코드 `CartCheckoutServiceImpl.HoldLimits.enforceSkuHoldBudget` 옆
5. **상한 검사를 `CartCheckoutServiceImpl.HoldLimits`(service.impl, package-private)로 이동**
   - 이유: `CartCheckoutServiceImpl` 631줄, 과집중 기준(600줄, 서로 다른 변경 이유) 초과
   - 변경 이유 차이: 상한 검사 대 가격 계산·원격 예약
   - 불변: cart 잠금, transaction 경계는 그대로 `checkoutLocked` 안
   - 기본값 위치: 여전히 `CartCheckoutServiceImpl` 생성자 `@Value` 한 곳(ADR-0113 결정 5)
   - Compose: 같은 값을 `ATLAS_CHECKOUT_BUYER_LIMIT_SKU_HOLD_BUDGET`, `ATLAS_CHECKOUT_BUYER_LIMIT_SKU_HOLD_BUDGET_WINDOW`로 전달
6. **끄기**
   - `expired-hold-cooldown=PT0S`: 만료·취소 쿨다운과 SKU 예산 모두 해제(한 Buyer로 반복하는 k6 하네스 값)
   - SKU 예산만 끄기: `sku-hold-budget-window`를 쿨다운 구간 이하(예: `PT0S`)로 설정

## 대안과 기각 이유

- 비교 조건: 같은 하네스(시간 1/10, hoarder 계정 4개 + 일반 구매자 4명, 780초, EXP-127)

| 안 | 일반 hold / 재고 부족 | hoarder 보유 몫 | 일반 구매자 오차단 | 판단 |
|---|---|---|---|---|
| 현행(main) | 13 / 599 | 0.985 | 0 | 기각, 노출 유지 |
| (a) 캠페인 queue(기존 Seller API, slot = 재고 5) | 618 / 0 | 0.793 | 0 | 운영자 도구로 잔존 |
| (b) SKU 미결제 보유 예산 | 404 / 192 | **0.312** | 0 | 채택 |
| (c) 계정 나이, 이메일 확인 관문 | `추가 검증` | — | — | 기각 |
| (d) 현행 유지 + 탐지 지표 | 현행 동일 | 0.985 | 0 | 기각 |
| Buyer별 쿨다운 30분 → 2시간 | `계산` | (b)와 같은 산술 | — | 기각 |

- (a) 캠페인 queue
  - hoarder가 여전히 재고의 80% 점유
  - Seller가 SKU마다 미리 상품 `ONLINE_STORE` 채널(상품 단위)을 끄고 Campaign을 열어야 함
  - 구매자 흐름이 queue로 전환, ticket당 1개
  - 자동 이전: cart checkout이 그 SKU를 거절하고 ticket을 요구하는 새 코드 요구
- (c) 계정 나이, 이메일 확인 관문
  - 이메일 확인은 이미 로그인 조건 → 효과 0
  - 계정 나이는 계정을 묵힌 hoarder를 통과시키고 새 정상 구매자를 차단
  - order 모듈이 계정 표를 읽어야 함(시제품만 만들고 측정 예산 소진으로 실행하지 않음)
- (d) 현행 유지 + 탐지 지표: 독점 유지, 탐지는 운영 가이드의 SKU별 질의로 대체
- Buyer별 쿨다운 2시간 연장: 재고가 많은 SKU에서 한 번 놓친 Buyer까지 2시간 차단, (b)는 예산 초과 SKU에서만 연장

## 결과

- 계정 k개 교대 hoarder의 정상 상태 몫: 약 `k × window / (구간 + window)`
  - 계정 4개: 10/130 × 4 ≈ 31%(측정 0.312)
  - 재고 상시 점유: 2시간 10분마다 이메일 확인을 마친 계정 13개 필요(현행 4개)
  - 취소 혼합: 계정당 약 15분 → 9개
  - 그보다 많은 계정을 쓰는 hoarder: 이 결정으로도 미차단, 그런 SKU는 캠페인 queue로 이전(운영 가이드)
- 정상 Buyer 지연: 예산 초과 SKU에서 한 번 결제 없이 놓으면 쿨다운 30분 대신 최대 2시간 대기
  - 미차단: 처음 사는 Buyer, 5분 안쪽으로 짧게 취소한 Buyer(하네스 일반 구매자 409 0건)
- 질의 비용: 대부분의 checkout은 Buyer 범위 질의 하나 추가
  - SKU 질의: 놓은 Buyer에게만 실행, V20 인덱스의 최근 범위만 조회
  - 측정: 1백만 행 임시 표에서 309행, 버퍼 314개
  - 대조: 하한 없을 때 10만 행, 버퍼 10,063개
- 409 사유: 응답과 로그로 구분 불가
  - 원인: `GlobalExceptionHandler`가 모든 409에 같은 `code`, `detail` 제공, 내부 문장 폐기
  - 조치: 운영 가이드의 "응답 메시지로 구분한다" 문장은 오류 → 정정

## 롤백

- `atlas.checkout-buyer-limit.sku-hold-budget-window=PT0S`: 예산 검사 해제, ADR-0113·ADR-0115의 Buyer별 쿨다운만 잔존
- V20 인덱스: 유지 허용
- 이전 jar 재배포: 무방

## 재검토 조건

- SKU 예산 409 민원 발생 시: 구간 축소 또는 예산 증액
- 운영 가이드의 SKU별 질의에서 재고가 많은 SKU가 15 재고·분 초과 시: 정상 이탈 차단 여부 확인 후 값 측정
- 2시간 10분마다 계정 13개 이상 독점 SKU 발견 시: 캠페인 queue 이전, 또는 재고 적은 SKU의 자동 queue 코드 측정
- 원격 예약 모드 location 조회 실패로 판매 가능 수량 0인 경우: 재고 과소 계산으로 예산 조기 발동, 그런 거절 발생 시 재고 계산 변경

## 검증 상태

- SKU 예산 효과: `측정`, EXP-127 시간 1/10 / hoarder 4계정, hoarder 몫 0.985 → 0.312
- 일반 구매자 오차단: `측정`, 같은 하네스 409 0건
- SKU 질의 비용: `측정`, 1백만 행 임시 표에서 309행 / buffer 314
- 계정 나이 / 쿨다운 2시간 대안: `추가 검증`, EXP-127 하네스
- 13계정 이상 hoarder: `설계상 제외`, 운영 가이드의 캠페인 queue 이전
