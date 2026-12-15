# EXP-127: 다계정 재고 독점 완화 네 안 비교

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `4 hoarder + 4 buyer`, S/P `-`

- 상태: 완료, (b) 채택(2026-11-30)
- 날짜: 2026-11-30
- 관련: [#783](https://github.com/Neo1228/ATLAS/issues/783), [#750](https://github.com/Neo1228/ATLAS/pull/750) 관측 근거
- 관련 결정: [ADR-0113](../02-decisions/adr/ADR-0113-buyer-checkout-hold-limits.md) 결정 6
- 관련 결정: [ADR-0115](../02-decisions/adr/ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md) 3절
- 관련 결정: [ADR-0088](../02-decisions/adr/ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md)의 캠페인 대기열 live ticket 상한

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | - |
| VU/thread | 4 hoarder + 4 buyer |
| duration | 780s |
| dataset | stock 5, SKU 1 |
| 공식 | 공식 미적용 (rate 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Hold-time scenario; no RPS |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- 안 0 / (a) / (b) 지표: `측정`(window 3개, 1초 표본 775~778개, 세 window 모두 오염 표기)
- M3 / M1 / M4 판정: `측정`(같은 window, 부하 조건은 표에 병기)
- 재점유 산술: `계산`(측정 보유 초와 계정 수 가정에서 재계산)
- 계정 나이 안(c): `설계상 제외`(시제품 commit 183c083e 빌드만 수행, 예산 소진; 결정성 논증이 대체 근거)
- 결제 후 재고 감소 / 다중 주기 평균: `설계상 제외`(지표는 보유 초 / 응답 수, 12분 상한)

## 문제 한 문장

- Buyer별 쿨다운: 만료 30분, 취소 보유 합 5분, 식별자마다 별도 적용
- 시나리오: 계정 4개가 window(10분)씩 교대, 재고 5개 SKU 점유, 쿨다운이 끝난 첫 계정의 재점유
- #750 관측: main에서 일반 구매자 hold 11번, `INSUFFICIENT_STOCK` 277번

## 사전 등록

- 원칙: 측정 전 작성과 커밋, 측정 뒤 지표와 판정 기준 불변
- 변경 시: "사전 등록과 달라진 점"에 이유와 함께 기재

### 비교할 안

| 기호 | 안 | 앱 | 설정 |
|---|---|---|---|
| 0 | 기준(= (d)의 차단 동작) | `origin/main` 36e4c60b | 아래 공통 축소값 |
| a | 캠페인 admission 대기열 판매(상세 아래) | 36e4c60b | 공통 축소값 |
| b | SKU별 미결제 보유 예산(상세 아래) | 이 브랜치 | 공통 + B `PT1M30S`, W `PT12M` |
| c | 계정 나이 관문(시제품, 상세 아래) | 시제품 commit | 공통 축소값, hoarder `created_at` 30일 전 |
| d | 현행 유지 + 탐지 지표만 | — | 0과 동일, 0의 수치 사용 |

- a 상세: 재고가 적은 SKU를 기존 캠페인 admission 대기열로만 판매
- a 방식: 코드 변경 없이 기존 Seller API 사용, 상품 `ONLINE_STORE` 채널 끄기
- a 설정: SKU admission policy `maxActiveCheckouts = 재고(5)`, Campaign 생성, 열기(ticket TTL 120초)
- a 구매자: 대기열 참가 → `CHECKOUT_ACTIVE`까지 1초마다 조회, 1개 주문
- a 주문 한도: ticket당 1개, 구매자당 live ticket 1개
- b 상세: SKU별 미결제 보유 예산, 결제 없이 끝난 hold의 수량 × 보유 초 합(모든 Buyer)
- b 조건: 구간 W 안에서 `재고 × B` 이상이면 해당 SKU에서 W 안에 hold를 결제 없이 놓은 Buyer의 새 hold를 409로 차단
- b 계기: 쿨다운과 동일, 만료 1회 또는 취소 보유 합 ≥ 5분
- b 예외: 처음 잡는 Buyer, 짧게 취소한 Buyer는 미차단
- b 재고 정의: 판매 가능 + 지금 잡힌 수량
- b 설정: 이 브랜치, 공통 + B `PT1M30S`, W `PT12M`(운영 제안 15분, 2시간의 1/10)
- c 상세: 계정 나이 관문, 재고(판매 가능 + 잡힌 수량) 10개 이하 SKU는 가입 7일 미만 계정의 hold를 409로 차단
- c 성질: 측정용 시제품, 저장소 미포함
- c 이메일 확인 관문: 이미 로그인 조건(`AccountRepository.findAccount`의 `email_verified_at IS NOT NULL`)이라 별도 측정 배제
- c 환경: 시제품 commit, 공통 축소값
- c 준비: setup 뒤 SQL로 hoarder 계정 4개의 `created_at`을 30일 전으로 이동(계정 사전 생성·묵힘)
- d: 현행 유지 + 탐지 지표만, 차단 동작이 0과 같아 별도 실행 없이 0의 수치 사용

### 공통 조건

- 스택: `load-tests/evidence/stack.sh`(앱 jar만 commit별 교체), 한 번에 스택 하나, 앱 인스턴스 하나
- 시간 축소 1/10, window: `ATLAS_CHECKOUT_WINDOW=PT1M`(운영 10분)
- 시간 축소 1/10, 만료 쿨다운: `ATLAS_CHECKOUT_BUYER_LIMIT_EXPIRED_HOLD_COOLDOWN=PT3M`(운영 30분)
- 시간 축소 1/10, 취소 보유 예산: `ATLAS_CHECKOUT_BUYER_LIMIT_CANCELLED_HOLD_BUDGET=PT30S`(운영 5분)
- (a) ticket TTL: 운영 기본 120초 유지, 축소 시 12초라 1초 조회로도 누락
- 부하(임시 k6, 저장소 미포함): #750 스크립트의 `multi` 단계 계승
- 부하 조건: 재고 5개 SKU 하나, 780초(= (b)의 한 주기 W + window = 13분)
- hoarder: 계정 4개(VU 4개, 계정마다 하나), 2초마다 시도
- hoarder 동작: 잡으면 재고 5개(장바구니) 또는 1개(대기열)를 window 끝까지 보유, 다시 시도
- 일반 구매자: 4명(계정 각자), 1개를 5초마다 시도, 잡으면 즉시 취소(hoarder 효과만 관측)
- 관측 1: DB 안 1초 표본기
- 관측 2: `inventory_pool`의 예약·판매 가능 수량
- 관측 3: hoarder 계정의 `inventory_reservation` RESERVED 수량
- 관측 4: k6 응답 로그
- 호스트 잠금: `measure-lock.sh` 보유 상태에서 실행
- 기록: window 시작·끝의 load1, 라벨 붙은 다른 스택
- 오염 표시: load1 > 8 또는 다른 스택 상주
- 근거: 지연이 아니라 보유 초와 응답 수를 세지만 오염 표시는 그대로 기재

### 지표

| 기호 | 지표 | 정의 |
|---|---|---|
| M1 | 일반 구매자 hold 성공 수 | 780초 동안 일반 구매자 응답이 hold(장바구니 2xx, 대기열 주문 RESERVED)인 수 |
| M2 | 일반 구매자 재고 부족 수 | `INSUFFICIENT_STOCK`(대기열은 주문 FAILED) |
| M3 | hoarder 보유 몫 | 표본기 초마다 hoarder가 쥔 수량의 합 ÷ (재고 5 × 표본 초 수) |
| M4 | 일반 구매자 오차단 | 재고와 무관한 거절 수(409 전부, 대기열 참가 오류, ticket 만료) |
| M5 | 복잡도 | 운영 코드 줄 수, 설정·스키마, 구매자 흐름, Seller 작업 |

- M4 상세: 409 `CONFLICT` 전부, 대기열 대기 시간 p50, p95도 기재

### 가설과 반증 기준

| 기호 | 예측 | 반증 |
|---|---|---|
| H0 | 기준에서 #750 한계 재현: M3 ≥ 0.85 | M3 < 0.85 |
| Ha | 대기열 slot = 재고, ticket당 1개, hoarder 점유 ≤ 계정 수(4). M2 = 0 | M2 > 0, M3 > 0.8, M1 < 3 × 기준 |
| Hb | 계정 4개 각 1회 점유 뒤 W(12분) 차단, M3 = 4/13 ≈ 0.31 | M3 > 0.40, M4 > 0, M1 < 3 × 기준 |
| Hc | 묵힌 계정 통과, 새 일반 구매자 차단: M1 = 0, M3 ≥ 0.85 | M1 > 0, M3 < 0.85 |

- Ha 부가: M1 ≥ 3 × 기준 M1
- Hb 부가: 0.20 ≤ M3 ≤ 0.40, M1 ≥ 3 × 기준 M1, M4 = 0

### 채택 규칙(측정 전 고정)

1. M4(일반 구매자 오차단) > 0인 안: 기본값 비활성
2. 남은 안 중 M3(hoarder 보유 몫) 최저, M1이 기준의 3배 미만이면 제외
3. Seller의 SKU별 사전 작업, 구매자 흐름 변경 안: "모든 SKU 기본 보호" 대신 운영자 도구 분류, 기본 보호 안과 문서 병기
4. M3 차이 0.05 이내: M5(복잡도) 낮은 안

### 사전 등록 수정(측정 전, 2026-11-30)

- (b)의 B: 10분(축소 `PT1M`)에서 15분(축소 `PT1M30S`)으로 변경
- 변경 이유 1: 10분이면 한 Buyer의 window 끝 직전(9분 59초) 1회 취소로 예산(재고 × 600초)에 1초 안쪽 접근
- 변경 이유 2: 기존 회귀 시험 `buyerWhoCancelsWholeStockHoldsJustBeforeTheWindowEndsCannotLoopThem`의 "쿨다운 뒤 재구매"가 다른 Buyer hold의 수초에 따라 갈림
- 15분 효과: 계정 하나의 1회(10분어치)는 Buyer별 쿨다운에 위임, 두 번째 계정부터 예산 적용
- Hb 영향: 계정 4개의 정상 상태 몫(4/13)은 B가 계정 3개 몫 이하면 불변, Hb 예측 유지
- 측정 시점: 이 수정 뒤 시작

## 결과

- 호스트 잠금: 측정 window마다 보유
- 아래 표: window 시작·끝 load1, 라벨 붙은 다른 스택
- 오염 판정: 사전 등록 기준(load1 > 8 또는 다른 스택)으로 세 window 모두 오염
- 오염 원인: 다른 에이전트의 `searchlat` 컨테이너 1개 상주, 호스트 load1 3~16
- 지표 성질: 지연이 아니라 보유 초·응답 수, 표에 그대로 기재, 표시 병기

| 안 | 앱 | window(load1 시작→끝) | M1 일반 hold | M2 재고 부족 | M3 hoarder 몫 | M4 일반 오차단 | hoarder hold / 409 |
|---|---|---:|---:|---:|---:|---|
| 0 기준(= d) | main 6176a5e8 | 8.07 → 13.75 | 13 | 599 | 0.985 | 0 | 13 / 919 |
| a 캠페인 대기열 | main 6176a5e8 | 14.98 → 3.09 | 618 | 0 | 0.793 | 0(대기 p50 0초, p95 0초/최대 2초) | 52 / 0 |
| b SKU 예산 | 이 브랜치 f9ae60cc | 15.91 → 13.19 | 404 | 192 | 0.312 | 0 | 4 / 1183 |
| c 계정 나이 | 시제품 | 설계상 제외(아래) | — | — | — | — | — |

- M3: 1초 표본 775~778개의 평균
- (b)의 0.312: 계정 4개의 window(1분) 1회 점유 뒤 W(12분) 차단 값(4/13 = 0.308)과 일치
- (b) 실행 hoarder hold: 계정마다 정확히 1번
- 409 사유: HTTP 응답으로 구분 불가
- 409 공통: 같은 `code`, `detail`, 내부 사유 문장은 응답·로그 미기재(`GlobalExceptionHandler`)
- k6 분류: `CONFLICT_*` 세분은 모두 `CONFLICT_other`, 일반 구매자 409가 0이라는 점만 M4로 사용
- (a) 일반 구매자: 재고 1개 구매 가능 초 0.988
- (a) hoarder: ticket당 1개로 계정 수(4)만큼, 재고의 80%까지 점유

### 가설 판정

| 가설 | 판정 |
|---|---|
| H0 | 지지: M3 0.985 ≥ 0.85 |
| Ha | 지지: M2 0, M3 0.793(0.5~0.8), M1 618 ≥ 39 |
| Hb | 지지: M3 0.312(0.20~0.40), M4 0, M1 404 ≥ 39 |
| Hc | 판정 없음: 설계상 제외(계정 나이 관문, 시제품 측정 0건) |

### 채택 규칙 적용

1. M4 > 0인 안: 0건
2. M3 최저: (b) 0.312, (a) 0.793은 hoarder가 재고의 80% 점유
3. (a): Seller의 SKU별 상품 `ONLINE_STORE` 채널 끄기, 상품 단위라 같은 상품의 다른 SKU도 꺼짐
4. (a) 계속: Campaign·admission policy 생성
5. (a) 계속: 구매자 흐름의 대기열 참가/조회/ticket당 1개 변경
6. (a) 분류: 운영자 도구, 운영 가이드에 기재
7. 해당 0건

→ (b) 채택([ADR-0117](../02-decisions/adr/ADR-0117-sku-unpaid-hold-budget-across-accounts.md), D-203)

### 복잡도(M5)

| 안 | 운영 코드 | 설정, 스키마 | 구매자 흐름 | Seller 할 일 |
|---|---|---|---|---|
| a | 0줄 | 0건(기존 Campaign/policy) | 대기열 참가/조회/ticket당 1개 주문 | SKU별 채널 끄기, policy, Campaign 개설 |
| b | `CartCheckoutServiceImpl.HoldLimits` 신설(상한 검사 이동 포함), 저장소 질의 2개, 생성자 설정 2개 | 설정 2개, V20 인덱스 1개 | 0건 | 0건 |
| c | 계정 테이블 질의 1개(order의 account 표 읽기, 모듈 경계 위반), 관문 분기 | 설정 1~2개 | 새 구매자는 7일 동안 재고 적은 SKU 미구매 | 0건 |
| d | 지표 1개 | 0건 | 0건 | 0건 |

### (c)를 돌리지 않은 이유

- 예산 소진: 시제품(commit 183c083e, 미병합) 빌드만 수행, 측정 배제
- 결과의 결정성 1: 로그인이 `email_verified_at IS NOT NULL` 요구, 이메일 확인 관문은 네 안 모두 통과
- 결과의 결정성 2: 계정 나이 관문은 7일 묵힌 hoarder를 통과시킴
- 결과의 결정성 3: 가입 7일 미만 정상 구매자를 전부 차단, 이 하네스의 일반 구매자는 모두 새 계정이라 M1 = 0
- 판정: Hc 미판정, 기각 근거는 위 논증과 (b)의 오차단 0·더 낮은 M3 측정

### 인덱스 범위(V20)

- 데이터: 1백만 행 임시 표(같은 Seller, SKU 하나가 30일에 걸친 10만 행, PostgreSQL 18.6, 같은 정의의 인덱스)
- 조건: `order_id >= (130분 전 UUIDv7 상수)`
- 결과: `Index Only Scan`, 309행, 버퍼 314개
- 하한 부재: 10만 행, 버퍼 10,063개
- 하한 함수화: `uuidv7(interval)`은 휘발성이라 인덱스 조건이 아닌 필터, 앱은 Java 상수 바인딩
- 비트 배치 확인: (b) 실행 DB의 앱 생성 order_id 408개 전부 20분 전 하한 이상
- 이어서: 1분 뒤 하한 미만, 앞 48비트 ms 배치가 Hibernate VERSION_7과 일치
- 지연: 부하 중 실행 시간 미주장

### 회귀 시험과 변이

- `CheckoutBuyerHoldLimitIntegrationTest`(운영 기본값) 7건 통과
- 새 시험 `accountsTakingTurnsCannotKeepALowStockSkuHeldButOtherBuyersStillCan`: 수정 전 코드(36e4c60b)에서 "Expecting code to raise a throwable"로 실패
- 변이 6개: 하나씩 삽입, 모두 실패 확인
- 변이 앞 3종: 예산 검사 건너뜀, 수량 가중 없음, 재고 무시(분모 1)
- 변이 뒤 3종: 짧은 취소도 놓은 Buyer로 계산, order_id 하한 미래, 잡힌 수량의 재고 차감
- 마지막 변이: 처음엔 생존, 재고 100개 시험에 다른 Buyer의 미결 hold 90개 추가로 포착

## 한계

- 시간 축소 1/10: window 1분, 쿨다운 3분, 취소 합 30초
- 이어서: 예산 90초, 구간 12분
- 환경: 단일 호스트, 앱 인스턴스 하나, 합성 부하, 세 window 모두 오염 표시
- 일반 구매자: 잡으면 즉시 취소, 결제로 인한 재고 감소는 설계상 제외(지표는 보유 초·응답 수)
- 780초: (b)의 한 주기, 여러 주기 평균은 설계상 제외(12분 상한, 단일 주기)
- hoarder 계정 증가: (b)에서도 몫 증가
- 정상 상태 몫: 계정 k개면 약 `k × 10분 / 130분`, 2시간 10분마다 13개면 재독점(main은 4개)
- 취소 혼합 hoarder: 계정마다 약 15분(취소 합 5분 미만 + window 1회) 점유, 9개면 독점
- 위 산술: 계산(측정 보유 초와 계정 수 가정에서 재계산)
- SKU 합: 여러 Buyer hold의 합이라 Buyer cart 잠금으로 미직렬화, 동시 종료 hold 1개만큼 지연 차단 가능성

## 재현

- 측정 스크립트(k6 2개, 표본기, 분석): 저장소 미포함
- 조건: 위 "공통 조건"과 동일
- 스택: `load-tests/evidence/stack.sh up <tag> <commit>`에 축소값 overlay 적용
- overlay 1: `ATLAS_CHECKOUT_WINDOW=PT1M`, `..._EXPIRED_HOLD_COOLDOWN=PT3M`
- overlay 2: `..._CANCELLED_HOLD_BUDGET=PT30S`, `..._SKU_HOLD_BUDGET=PT1M30S`
- overlay 3: `..._SKU_HOLD_BUDGET_WINDOW=PT12M`
- overlay 전달: `EV_COMPOSE_FILES`
