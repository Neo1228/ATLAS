# EXP-127: 계정 여러 개로 번갈아 잡는 재고 독점을 막는 네 안을 같은 하네스로 비교한다

- 상태: 사전 등록(측정 전)
- 날짜: 2026-11-30
- 관련: [#783](https://github.com/Neo1228/ATLAS/issues/783), [#750](https://github.com/Neo1228/ATLAS/pull/750) 관측 근거, [ADR-0113](../02-decisions/adr/ADR-0113-buyer-checkout-hold-limits.md) 결정 6, [ADR-0115](../02-decisions/adr/ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md) 3절, [ADR-0088](../02-decisions/adr/ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md)(캠페인 대기열 live ticket 상한)

## 문제 한 문장

Buyer별 쿨다운(만료 30분, 취소 보유 합 5분)은 식별자마다 따로 걸려, 계정 4개가 window(10분)씩 돌아가며 재고 5개 SKU를 잡으면 쿨다운이 끝난 첫 계정이 다시 잡는다(#750 관측: main에서 일반 구매자 hold 11번, `INSUFFICIENT_STOCK` 277번).

## 사전 등록

측정 전에 쓰고 커밋한 절이다. 측정 뒤에 지표·판정 기준을 바꾸지 않는다. 바꿔야 하면 "사전 등록과 달라진 점"에 이유와 함께 적는다.

### 비교할 안

| 기호 | 안 | 앱 | 설정 |
|---|---|---|---|
| 0 | 기준(= (d)의 차단 동작) | `origin/main` 36e4c60b | 아래 공통 축소값 |
| a | 재고가 적은 SKU를 기존 캠페인 admission 대기열로만 판다. 코드 변경 없이 기존 Seller API로: 상품 `ONLINE_STORE` 채널 끄기, SKU admission policy `maxActiveCheckouts = 재고(5)`, Campaign 생성·열기(ticket TTL 120초). 구매자는 대기열 참가 → `CHECKOUT_ACTIVE`까지 1초마다 조회 → 1개 주문(ticket당 1개, 구매자당 live ticket 1개) | 36e4c60b | 공통 축소값 |
| b | SKU별 미결제 보유 예산: 결제하지 않고 끝난 hold의 수량 × 보유 초 합(모든 Buyer)이 구간 W 안에서 `재고 × B` 이상이면, 그 SKU에서 W 안에 hold를 결제하지 않고 놓은 Buyer(계기는 쿨다운과 같음: 만료 1회 또는 취소 보유 합 ≥ 5분)의 새 hold를 409로 막는다. 처음 잡는 Buyer와 짧게 취소한 Buyer는 막지 않는다. 재고 = 판매 가능 + 지금 잡힌 수량 | 이 브랜치 | 공통 + B `PT1M30S`, W `PT12M`(운영 제안 15분·2시간의 1/10) |
| c | 계정 나이 관문: 재고(판매 가능 + 잡힌 수량) 10개 이하 SKU는 가입 7일 미만 계정의 hold를 409로 막는다(측정용 시제품, 저장소에 넣지 않음). 이메일 확인 관문은 이미 로그인 조건(`AccountRepository.findAccount`의 `email_verified_at IS NOT NULL`)이라 따로 재지 않는다 | 시제품 commit | 공통 축소값. setup 뒤 SQL로 hoarder 계정 4개의 `created_at`을 30일 전으로 옮긴다(계정을 미리 만들어 묵히는 hoarder) |
| d | 현행 유지 + 탐지 지표만 | — | 차단 동작이 0과 같으므로 따로 돌리지 않고 0의 수치를 쓴다 |

### 공통 조건

- 스택: `load-tests/evidence/stack.sh`(앱 jar만 commit별로 바꿈), 한 번에 스택 하나, 앱 인스턴스 하나.
- 시간 축소 1/10: `ATLAS_CHECKOUT_WINDOW=PT1M`, `ATLAS_CHECKOUT_BUYER_LIMIT_EXPIRED_HOLD_COOLDOWN=PT3M`, `ATLAS_CHECKOUT_BUYER_LIMIT_CANCELLED_HOLD_BUDGET=PT30S`(운영 10분, 30분, 5분). (a)의 ticket TTL만 운영 기본 120초 그대로(축소하면 12초라 1초 조회로도 놓친다).
- 부하(임시 k6, 저장소에 넣지 않음, #750 스크립트의 `multi` 단계를 이어받음): 재고 5개 SKU 하나, 780초(= (b)의 한 주기 W + window = 13분). hoarder는 계정 4개(VU 4개, 계정마다 하나)로 2초마다 시도, 잡으면 재고 5개(장바구니) 또는 1개(대기열)를 window가 끝날 때까지 두고 다시 시도. 일반 구매자 4명(계정 각자)은 1개를 5초마다 시도하고 잡으면 곧바로 취소한다(hoarder 효과만 보려고).
- 관측: DB 안 1초 표본기(`inventory_pool`의 예약·판매 가능 수량과, hoarder 계정이 쥔 `inventory_reservation` RESERVED 수량), k6 응답 로그.
- 호스트 잠금(`measure-lock.sh`)을 쥐고 돌리고, 창 시작·끝의 load1과 라벨 붙은 다른 스택을 적는다. load1 > 8이거나 다른 스택이 떠 있으면 그 창을 오염으로 표시한다(이 측정은 지연이 아니라 보유 초와 응답 수를 세지만 그대로 적는다).

### 지표

| 기호 | 지표 | 정의 |
|---|---|---|
| M1 | 일반 구매자 hold 성공 수 | 780초 동안 일반 구매자 응답이 hold(장바구니 2xx, 대기열 주문 RESERVED)인 수 |
| M2 | 일반 구매자 재고 없음 수 | `INSUFFICIENT_STOCK`(대기열은 주문 FAILED) |
| M3 | hoarder 보유 몫 | 표본기 초마다 hoarder가 쥔 수량의 합 ÷ (재고 5 × 표본 초 수) |
| M4 | 일반 구매자 오차단 | 재고와 무관한 거절(409 `CONFLICT` 전부, 대기열 참가 오류, 기다리다 ticket 만료) 수. 대기열은 대기 시간 p50·p95도 적는다 |
| M5 | 복잡도 | 운영 코드 변경 줄 수, 새 설정·스키마, 구매자 화면 흐름 변경, Seller가 SKU마다 할 일 |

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

- (b)의 B를 10분(축소 `PT1M`)에서 15분(축소 `PT1M30S`)으로 바꿨다. 10분이면 한 Buyer가 재고 전부를 window 끝 직전(9분 59초)에 한 번 취소한 것만으로 예산(재고 × 600초)에 1초 안쪽까지 닿아, 기존 회귀 시험 `buyerWhoCancelsWholeStockHoldsJustBeforeTheWindowEndsCannotLoopThem`의 "쿨다운 뒤 다시 산다"가 다른 Buyer hold의 몇 초에 따라 갈린다. 15분이면 계정 하나의 한 번(10분어치)은 Buyer별 쿨다운에 맡기고 두 번째 계정부터 예산이 걸린다. 계정 4개의 정상 상태 몫(4/13)은 B가 계정 3개 몫 이하면 바뀌지 않으므로 Hb 예측은 그대로다. 측정은 이 수정 뒤에 시작했다.
