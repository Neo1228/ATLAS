# EXP-127: 계정 여러 개로 번갈아 잡는 재고 독점을 막는 네 안을 같은 하네스로 비교한다

- 상태: 완료((b) 채택, 2026-11-30)
- 날짜: 2026-11-30
- 관련: [#783](https://github.com/Neo1228/ATLAS/issues/783), [#750](https://github.com/Neo1228/ATLAS/pull/750) 관측 근거, [ADR-0113](../02-decisions/adr/ADR-0113-buyer-checkout-hold-limits.md) 결정 6, [ADR-0115](../02-decisions/adr/ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md) 3절, [ADR-0088](../02-decisions/adr/ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md)(캠페인 대기열 live ticket 상한)

## 문제 한 문장

Buyer별 쿨다운(만료 30분, 취소 보유 합 5분)은 식별자마다 따로 걸려, 계정 4개가 window(10분)씩 돌아가며 재고 5개 SKU를 잡으면 쿨다운이 끝난 첫 계정이 다시 잡는다(#750 관측: main에서 일반 구매자 hold 11번, `INSUFFICIENT_STOCK` 277번).

## 사전 등록

측정 전에 쓰고 커밋한 절이다. 측정 뒤에 지표, 판정 기준을 바꾸지 않는다. 바꿔야 하면 "사전 등록과 달라진 점"에 이유와 함께 적는다.

### 비교할 안

| 기호 | 안 | 앱 | 설정 |
|---|---|---|---|
| 0 | 기준(= (d)의 차단 동작) | `origin/main` 36e4c60b | 아래 공통 축소값 |
| a | 재고가 적은 SKU를 기존 캠페인 admission 대기열로만 판다. 코드 변경 없이 기존 Seller API로: 상품 `ONLINE_STORE` 채널 끄기, SKU admission policy `maxActiveCheckouts = 재고(5)`, Campaign 생성, 열기(ticket TTL 120초). 구매자는 대기열 참가 → `CHECKOUT_ACTIVE`까지 1초마다 조회 → 1개 주문(ticket당 1개, 구매자당 live ticket 1개) | 36e4c60b | 공통 축소값 |
| b | SKU별 미결제 보유 예산: 결제하지 않고 끝난 hold의 수량 × 보유 초 합(모든 Buyer)이 구간 W 안에서 `재고 × B` 이상이면, 그 SKU에서 W 안에 hold를 결제하지 않고 놓은 Buyer(계기는 쿨다운과 같음: 만료 1회 또는 취소 보유 합 ≥ 5분)의 새 hold를 409로 막는다. 처음 잡는 Buyer와 짧게 취소한 Buyer는 막지 않는다. 재고 = 판매 가능 + 지금 잡힌 수량 | 이 브랜치 | 공통 + B `PT1M30S`, W `PT12M`(운영 제안 15분, 2시간의 1/10) |
| c | 계정 나이 관문: 재고(판매 가능 + 잡힌 수량) 10개 이하 SKU는 가입 7일 미만 계정의 hold를 409로 막는다(측정용 시제품, 저장소에 넣지 않음). 이메일 확인 관문은 이미 로그인 조건(`AccountRepository.findAccount`의 `email_verified_at IS NOT NULL`)이라 따로 재지 않는다 | 시제품 commit | 공통 축소값. setup 뒤 SQL로 hoarder 계정 4개의 `created_at`을 30일 전으로 옮긴다(계정을 미리 만들어 묵히는 hoarder) |
| d | 현행 유지 + 탐지 지표만 | — | 차단 동작이 0과 같으므로 따로 돌리지 않고 0의 수치를 쓴다 |

### 공통 조건

- 스택: `load-tests/evidence/stack.sh`(앱 jar만 commit별로 바꿈), 한 번에 스택 하나, 앱 인스턴스 하나
- 시간 축소 1/10: `ATLAS_CHECKOUT_WINDOW=PT1M`, `ATLAS_CHECKOUT_BUYER_LIMIT_EXPIRED_HOLD_COOLDOWN=PT3M`, `ATLAS_CHECKOUT_BUYER_LIMIT_CANCELLED_HOLD_BUDGET=PT30S`(운영 10분, 30분, 5분). (a)의 ticket TTL만 운영 기본 120초 그대로(축소하면 12초라 1초 조회로도 놓친다)
- 부하(임시 k6, 저장소에 넣지 않음, #750 스크립트의 `multi` 단계를 이어받음): 재고 5개 SKU 하나, 780초(= (b)의 한 주기 W + window = 13분). hoarder는 계정 4개(VU 4개, 계정마다 하나)로 2초마다 시도, 잡으면 재고 5개(장바구니) 또는 1개(대기열)를 window가 끝날 때까지 두고 다시 시도. 일반 구매자 4명(계정 각자)은 1개를 5초마다 시도하고 잡으면 곧바로 취소한다(hoarder 효과만 보려고)
- 관측: DB 안 1초 표본기(`inventory_pool`의 예약, 판매 가능 수량과, hoarder 계정이 쥔 `inventory_reservation` RESERVED 수량), k6 응답 로그
- 호스트 잠금(`measure-lock.sh`)을 쥐고 돌리고, 창 시작, 끝의 load1과 라벨 붙은 다른 스택을 적는다. load1 > 8이거나 다른 스택이 떠 있으면 그 창을 오염으로 표시한다(이 측정은 지연이 아니라 보유 초와 응답 수를 세지만 그대로 적는다)

### 지표

| 기호 | 지표 | 정의 |
|---|---|---|
| M1 | 일반 구매자 hold 성공 수 | 780초 동안 일반 구매자 응답이 hold(장바구니 2xx, 대기열 주문 RESERVED)인 수 |
| M2 | 일반 구매자 재고 없음 수 | `INSUFFICIENT_STOCK`(대기열은 주문 FAILED) |
| M3 | hoarder 보유 몫 | 표본기 초마다 hoarder가 쥔 수량의 합 ÷ (재고 5 × 표본 초 수) |
| M4 | 일반 구매자 오차단 | 재고와 무관한 거절(409 `CONFLICT` 전부, 대기열 참가 오류, 기다리다 ticket 만료) 수. 대기열은 대기 시간 p50, p95도 적는다 |
| M5 | 복잡도 | 운영 코드 변경 줄 수, 새 설정, 스키마, 구매자 화면 흐름 변경, Seller가 SKU마다 할 일 |

### 가설과 반증 기준

| 기호 | 예측 | 반증 |
|---|---|---|
| H0 | 기준에서 #750 한계가 재현된다: M3 ≥ 0.85 | M3 < 0.85 |
| Ha | 대기열은 slot = 재고이고 ticket당 1개라 hoarder가 계정 수(4)보다 많이 잡지 못한다: M2 = 0, 0.5 ≤ M3 ≤ 0.8, M1 ≥ 3 × 기준 M1 | M2 > 0 또는 M3 > 0.8 또는 M1 < 3 × 기준 |
| Hb | 계정 4개가 각각 한 번씩 잡은 뒤 W(12분) 동안 막혀 M3 ≈ 4/13 ≈ 0.31: 0.20 ≤ M3 ≤ 0.40, M1 ≥ 3 × 기준 M1, M4 = 0 | M3 > 0.40 또는 M4 > 0 또는 M1 < 3 × 기준 |
| Hc | 묵힌 계정은 관문을 지나고 새 일반 구매자는 막힌다: M1 = 0, M3 ≥ 0.85 | M1 > 0 또는 M3 < 0.85 |

### 채택 규칙(측정 전 고정)

1. M4(일반 구매자 오차단) > 0인 안은 기본값으로 켜지 않는다.
2. 남은 안 중 M3(hoarder 보유 몫)이 가장 낮은 안. M1이 기준의 3배 미만이면 제외.
3. Seller가 SKU마다 미리 해야 하거나 구매자 흐름을 바꾸는 안은 "모든 SKU 기본 보호"가 아니라 운영자 도구로 분류하고, 기본 보호 안과 함께 문서로 남긴다.
4. M3 차이가 0.05 이내면 M5(복잡도)가 낮은 안.

### 사전 등록 수정(측정 전, 2026-11-30)

- (b)의 B를 10분(축소 `PT1M`)에서 15분(축소 `PT1M30S`)으로 바꿨다. 10분이면 한 Buyer가 재고 전부를 window 끝 직전(9분 59초)에 한 번 취소한 것만으로 예산(재고 × 600초)에 1초 안쪽까지 닿아, 기존 회귀 시험 `buyerWhoCancelsWholeStockHoldsJustBeforeTheWindowEndsCannotLoopThem`의 "쿨다운 뒤 다시 산다"가 다른 Buyer hold의 몇 초에 따라 갈린다. 15분이면 계정 하나의 한 번(10분어치)은 Buyer별 쿨다운에 맡기고 두 번째 계정부터 예산이 걸린다. 계정 4개의 정상 상태 몫(4/13)은 B가 계정 3개 몫 이하면 바뀌지 않으므로 Hb 예측은 그대로다. 측정은 이 수정 뒤에 시작했다

## 결과

측정 창마다 호스트 잠금을 쥐었다. 창 시작, 끝 load1과 라벨 붙은 다른 스택은 아래와 같고, 사전 등록 기준(load1 > 8 또는 다른 스택)으로 세 창 모두 **오염**이다(다른 에이전트의 `searchlat` 컨테이너 1개가 내내 떠 있었고 호스트 load1이 3~16이었다). 지표는 지연이 아니라 보유 초, 응답 수라 표에 그대로 싣되, 이 표시를 남긴다.

| 안 | 앱 | 창(load1 시작→끝) | M1 일반 hold | M2 재고 없음 | M3 hoarder 몫 | M4 일반 오차단 | hoarder hold / 409 |
|---|---|---|---:|---:|---:|---:|---|
| 0 기준(= d) | main 6176a5e8 | 8.07 → 13.75 | 13 | 599 | 0.985 | 0 | 13 / 919 |
| a 캠페인 대기열 | main 6176a5e8 | 14.98 → 3.09 | 618 | 0 | 0.793 | 0(대기 p50 0초, p95 0초, 최대 2초) | 52 / 0 |
| b SKU 예산 | 이 브랜치 f9ae60cc | 15.91 → 13.19 | 404 | 192 | 0.312 | 0 | 4 / 1183 |
| c 계정 나이 | 시제품 | 돌리지 않음(아래) | — | — | — | — | — |

- M3는 1초 표본 775~778개의 평균이다. (b)의 0.312는 계정 4개가 window(1분)씩 한 번 잡은 뒤 W(12분) 동안 막힌 값(4/13 = 0.308)과 같다. (b) 실행의 hoarder hold는 계정마다 정확히 1번이었다
- 409 사유는 HTTP 응답으로 구분되지 않는다. 모든 409가 같은 `code`, `detail`이고 내부 사유 문장은 응답, 로그에 남지 않는다(`GlobalExceptionHandler`). 그래서 k6 분류의 `CONFLICT_*` 세분은 모두 `CONFLICT_other`로 나왔고, 일반 구매자의 409가 0이라는 것만 M4로 쓴다
- (a)의 일반 구매자는 재고 1개를 거의 늘 살 수 있었다(재고 있는 초 0.988). hoarder는 ticket당 1개라 계정 수(4)만큼, 즉 재고의 80%까지 잡았다

### 가설 판정

| 가설 | 판정 |
|---|---|
| H0 | 지지: M3 0.985 ≥ 0.85 |
| Ha | 지지: M2 0, M3 0.793(0.5~0.8), M1 618 ≥ 39 |
| Hb | 지지: M3 0.312(0.20~0.40), M4 0, M1 404 ≥ 39 |
| Hc | 판정 없음: 돌리지 않았다 |

### 채택 규칙 적용

1. M4 > 0인 안 없음.
2. M3 최저는 (b) 0.312. (a) 0.793은 hoarder가 여전히 재고의 80%를 쥔다.
3. (a)는 Seller가 SKU마다 미리 상품 `ONLINE_STORE` 채널을 끄고(상품 단위라 같은 상품의 다른 SKU도 꺼진다) Campaign, admission policy를 만들어야 하고, 구매자 흐름이 대기열 참가, 조회, ticket당 1개로 바뀐다. 운영자 도구로 분류하고 운영 가이드에 남긴다.
4. 해당 없음.

→ (b) 채택([ADR-0117](../02-decisions/adr/ADR-0117-sku-unpaid-hold-budget-across-accounts.md), D-203).

### 복잡도(M5)

| 안 | 운영 코드 | 설정, 스키마 | 구매자 흐름 | Seller 할 일 |
|---|---|---|---|---|
| a | 0줄 | 없음(기존 Campaign, policy) | 대기열 참가 → 조회 → ticket당 1개 주문 | SKU마다 채널 끄기, policy, Campaign 개설 |
| b | `BuyerHoldLimits` 신설(상한 검사 이동 포함), 저장소 질의 2개, 생성자 설정 2개 | 설정 2개, V20 인덱스 1개 | 없음 | 없음 |
| c | 계정 테이블을 읽는 질의 1개(order가 account 표를 읽는 모듈 경계 위반), 관문 분기 | 설정 1~2개 | 새 구매자는 7일 동안 재고 적은 SKU를 못 삼 | 없음 |
| d | 지표 1개 | 없음 | 없음 | 없음 |

### (c)를 돌리지 않은 이유

실행 예산이 다해 시제품(commit 183c083e, 병합하지 않음)은 빌드만 하고 측정하지 않았다. 결과는 코드에서 정해진다: 로그인이 이미 `email_verified_at IS NOT NULL`을 요구해 이메일 확인 관문은 네 안 모두에서 지나가고, 계정 나이 관문은 계정을 7일 묵힌 hoarder를 그대로 두고(그러면 M3는 기준과 같은 차단 동작) 가입 7일 미만의 정상 구매자를 모두 막는다(이 하네스의 일반 구매자는 모두 새 계정이라 M1 = 0). 측정하지 않았으므로 Hc는 판정하지 않고, 기각 근거는 이 논증과 (b)가 오차단 0으로 더 낮은 M3를 낸 측정이다.

### 인덱스 범위(V20)

1백만 행 임시 표(같은 Seller, 그중 SKU 하나가 30일에 걸친 10만 행, PostgreSQL 18.6, 같은 정의의 인덱스)에서 `order_id >= (130분 전 UUIDv7 상수)` 조건은 `Index Only Scan`으로 309행, 버퍼 314개를 읽었고, 하한이 없으면 10만 행, 버퍼 10,063개였다. 하한을 `uuidv7(interval)` 함수로 주면 휘발성이라 인덱스 조건이 아니라 필터가 되므로 앱은 Java에서 만든 상수를 바인딩한다. (b) 실행 DB에서 앱이 만든 order_id 408개는 모두 20분 전 하한 이상, 1분 뒤 하한 미만이어서 비트 배치(앞 48비트 ms)가 Hibernate VERSION_7과 맞았다. 부하 중 실행 시간은 주장하지 않는다.

### 회귀 시험과 변이

`CheckoutBuyerHoldLimitIntegrationTest`(운영 기본값) 7건 통과. 새 시험 `accountsTakingTurnsCannotKeepALowStockSkuHeldButOtherBuyersStillCan`은 수정 전 코드(36e4c60b)에서 "Expecting code to raise a throwable"로 실패했다. 변이 6개를 하나씩 넣어 모두 실패를 확인했다: 예산 검사 건너뜀, 수량 가중 없음, 재고 무시(분모 1), 짧은 취소도 놓은 Buyer로 셈, order_id 하한을 미래로, 잡힌 수량을 재고에서 뺌(마지막 것은 처음엔 살아남아 재고 100개 시험에 다른 Buyer의 미결 hold 90개를 더해 잡았다).

## 한계

- 시간을 1/10로 줄였고(window 1분, 쿨다운 3분, 취소 합 30초, 예산 90초, 구간 12분), 단일 호스트, 앱 인스턴스 하나, 합성 부하다. 세 창 모두 오염 표시다
- 일반 구매자는 잡으면 곧바로 취소한다. 결제로 재고가 줄어드는 경우는 재지 않았다
- 780초는 (b)의 한 주기다. 여러 주기의 평균은 재지 않았다
- hoarder가 계정을 더 쓰면 (b)에서도 몫이 는다: 계정 k개면 정상 상태 몫은 약 `k × 10분 / 130분`, 2시간 10분마다 13개면 다시 독점한다(main은 4개). 취소를 섞는 hoarder는 계정마다 약 15분(취소 합 5분 미만 + window 한 번)을 잡으므로 9개면 독점한다. 측정하지 않은 산술이다
- SKU 합은 여러 Buyer의 hold를 더하므로 Buyer cart 잠금으로 직렬화되지 않는다. 동시에 끝난 hold 하나만큼 늦게 막을 수 있다

## 재현

측정 스크립트(k6 두 개, 표본기, 분석)는 저장소에 넣지 않았다. 조건은 위 "공통 조건"과 같고, 스택은 `load-tests/evidence/stack.sh up <tag> <commit>`에 축소값 overlay(`ATLAS_CHECKOUT_WINDOW=PT1M`, `..._EXPIRED_HOLD_COOLDOWN=PT3M`, `..._CANCELLED_HOLD_BUDGET=PT30S`, `..._SKU_HOLD_BUDGET=PT1M30S`, `..._SKU_HOLD_BUDGET_WINDOW=PT12M`)를 `EV_COMPOSE_FILES`로 얹었다.
