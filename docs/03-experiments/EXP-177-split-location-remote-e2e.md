# EXP-177: split-location remote 부분 취소 e2e

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `S0/P0`

- 상태: 측정 완료, 실제 스택 단일 호스트, 최종 run 1회(59/59 통과)
- 날짜: 2026-12-09
- 관련: [#1217](https://github.com/Neo1228/ATLAS/issues/1217), [ADR-0158](../02-decisions/adr/ADR-0158-location-scoped-seller-cancellation.md), [EXP-054](EXP-054-location-split-allocation.md), [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능 e2e) |
| rate | 미해당 (run당 checkout 1건, 요청 순차) |
| VU/thread | 1 (순차). 같은 key replay 1단계만 동시 3요청 |
| duration | 82초 (최종 run, setup부터 마지막 검증까지) |
| dataset | seller 1; SKU 1; location 2 (A=2, B=3); buyer 1; order 1 (수량 4, 단가 1,000원) |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | 검증 항목 59건 전부 통과 여부 |
| 한계 | 단일 호스트, 최종 run 1회, host load1 6.93, PayPal Sandbox 1회 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- README stage 7 "부분 이행, 부분 환불"이 `부분`인 사유: "split-location remote 별도"
- ADR-0158 location별 출고 전 취소의 기존 근거: `OrderRefundServiceImplLocationCancellationTest` 단위 테스트 한정
- split allocation 결제의 기존 근거: fake location 통합 테스트 한정
- 질문: 실제 location runtime 2개와 실제 PayPal Sandbox에서도 같은 계약이 성립하는가

## 가설

- H1: 어느 location도 단독 충족 불가한 수량(A=2, B=3, 구매 4)의 분할 예약(A 2, B 2), 승인 후 capture 성공, 주문 PAID
- H2: A location 수량만 취소 시 환불 KRW와 PayPal refund 금액의 비례, refund item의 `fulfillmentLocationId` 저장, restock은 A에만 도착, B 불변
- H3: 같은 `Idempotency-Key` 재전송은 같은 refund 반환과 추가 restock 0건, 같은 key의 다른 body와 location 할당량 초과는 409
- H4: 실행 뒤 location 재고 합, settlement ledger, PayPal refund 건수, payment attempt 상태의 보존 규칙 준수
- 반증 조건: 검증 항목 1건 이상 실패 시 해당 가설 기각, 코드 수정과 PostgreSQL 통합 테스트 회귀 추가

## 조건

- 구성: ATLAS 호스트 프로세스 1개(JDK 25, `atlas.order-inventory-reservation.enabled=true`, `split-allocation-enabled=true`)
- location runtime 2개: 각자 PostgreSQL 18.6, 고정 location ID `…0001`(A), `…0002`(B), Docker
- 앱 PostgreSQL 18.6, Mailpit: Docker
- PayPal: 실제 Sandbox(`api-m.sandbox.paypal.com`), stub, MockWebServer, fake provider 0건
- 구매자 승인: headless Chromium의 Sandbox 구매자 계정 로그인과 실제 PayPal 승인 화면 승인
- FX: BOK ECOS 키가 없어 `SYNTHETIC_FIXTURE` 1,400 KRW/USD 스냅샷만 DB에 삽입 (capture 286 USD cents = round(4,000 / 1,400 × 100))
- seller 위치 표(`inventory_location`)는 runtime의 고정 ID로 SQL 삽입 (공개 API가 위치 ID를 새로 발급하므로 `SplitAllocationCheckoutIntegrationTest`와 같은 방식)
- 재고와 예약은 location runtime HTTP만 사용
- 실행: `REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 SKIP_BUILD=1 bash load-tests/split-location-e2e/run-local.sh`
- measure-lock 단독 보유, 시작 시 load 6.93/10.52/10.56 (1/5/15분)
- 하네스: [`load-tests/split-location-e2e/`](../../load-tests/split-location-e2e/), 공유 도구 `load-tests/paypal-real-fault/sandbox-session.mjs`

## 시나리오와 결과

| 단계 | 요청 | 기대 | 결과 |
|---|---|---|---|
| S0 | location A/B에 재고 2/3 시딩 | available 2/3, reserved/claimed 0 | 통과 |
| S1 | 수량 4 checkout | RESERVED, workflow 할당 A=2/B=2, A available 0/reserved 2, B available 1/reserved 2 | 통과 |
| S2 | 결제 제출 → Sandbox 승인 → return | PAID/CAPTURED, workflow CLAIMED, A/B claimed 2/2, PayPal capture COMPLETED 1건 286 cents, ledger capture 4,000원 | 통과 |
| S3 | A 수량 3 취소, 미등록 location 취소 | 둘 다 409, refund·restock 행 0건 | 통과 |
| S4 | A 수량 2 취소(key `…-cancel-a`) | 200, 2,000원, PayPal refund COMPLETED 143 cents, refund item location A, restock A에만, B 불변 | 통과 |
| S5 | 같은 key 재전송, 같은 key 다른 수량/location, A 추가 취소 | 200 같은 refund / 409 / 409 / 409, refund 1건, restock key 1건, 재고 불변 | 통과 |
| S6 | B 수량 1 취소, 같은 key 동시 3요청 | 3건 모두 200, 같은 refund, B available +1, A 불변 | 통과 |
| INV | 불변식 | 아래 표 | 통과 |
| S7 | 남은 B 수량 1 취소 | 전량 환불, 두 location 초기 재고 복원, PayPal refund 3건 합 286 cents | 통과 |

### 금액

| 항목 | 값 |
|---|---|
| capture | 4,000원 = 286 cents |
| 환불 1 (A 2개) | 2,000원 = 143 cents (정확한 비례값 142.86) |
| 환불 2 (B 1개) | 1,000원 = 71 cents (누적 214 cents = round(3,000 / 1,400 × 100)) |
| 환불 3 (B 1개) | 1,000원 = 72 cents (누적 286 cents = capture) |
| PayPal 쪽 refund 3건 합 | 286 cents = capture |
| ledger capture / refund | 4,000원 / 4,000원 (refund journal 3건, 차대 불균형 0) |

### location 재고

| 시점 (initial / available / reserved / claimed) | A | B |
|---|---|---|
| 시딩 | 2 / 2 / 0 / 0 | 3 / 3 / 0 / 0 |
| 분할 예약 후 | 2 / 0 / 2 / 0 | 3 / 1 / 2 / 0 |
| capture 후 | 2 / 0 / 0 / 2 | 3 / 1 / 0 / 2 |
| A 취소 후 | 2 / 2 / 0 / 0 | 3 / 1 / 0 / 2 (불변) |
| B 부분 취소 후 | 2 / 2 / 0 / 0 (불변) | 3 / 2 / 0 / 1 |
| 전량 환불 후 | 2 / 2 / 0 / 0 | 3 / 3 / 0 / 0 |

### 불변식 (부분 취소 직후, S7 이전)

| 불변식 | 값 |
|---|---|
| location available+reserved 합 = 초기 합 − 남은 판매량 | 5 − 1 = 4 = 4 |
| location별 initial = available+reserved+claimed | A, B 모두 성립 |
| refund 요청 / payment refund operation | 2건 / 2건 COMPLETED, KRW 합 3,000원 |
| PayPal COMPLETED refund | 2건, 합 214 cents = 저장 operation 합 |
| location DB restock ledger | A 2, B 1 |
| payment attempt | CAPTURED (종결) |
| 주문 / workflow | PAID / CLAIMED |
| 5초 뒤 재고, ledger, refund 건수 | 불변 (늦은 이중 restock 0건) |

## 해석

- H1~H4 전부 통과, 코드 결함 0건, 코드 수정 0건
- 반올림: 환불마다 따로 반올림하면 143 + 71 + 71 = 285 cents로 1 cent 잔여, 누적 KRW를 한 번 반올림하는 방식(`PaymentRefundWorkflow`)으로 합 286 cents(capture와 동일)
- 이중 restock 0건: 같은 key 동시 3요청, 순차 재전송, 거절 요청 뒤 location DB `inventory_reservation_restock` 합 불변
- 한 요청의 item당 location 1곳(`Duplicate cancellation item ids must be combined`): A와 B 동시 취소에는 요청 2회 필요, 설계 제약이며 결함 아님

## GUI

시계열 패널은 Prometheus 2초 scrape, 표 패널은 location runtime·앱 DB의 PostgreSQL datasource를 같은 Grafana(12.1.1)에 연결하고 공식 image renderer로 캡처했다. 시각은 Grafana 표시(Asia/Seoul)와 UTC를 병기한다.

### 취소 API 누적 요청 (status별)

![취소 API 누적 요청](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1220/cancel-requests-by-status.png)

- 1600x720, sha256 `9ea8767d8878b0f15873d5b6d90bb729739ccf861e28756ee7e2874f07563ae3`
- 2026-12-09 04:53:56–04:54:58 UTC (13:53:56–13:54:58 KST), 첫 취소 요청 2초 전부터
- 최종값 HTTP 200 6건(A 취소, 재전송, B 동시 3요청, 마지막 취소), HTTP 409 5건(할당량 초과, 미등록 location, 같은 key 다른 body 2건, A 추가 취소)
- 13:54:05–13:54:28 구간의 평탄선은 하네스가 같은 시점의 표 패널 3장을 캡처한 시간이며 요청이 없는 구간

### A 취소 직후: location별 재고

![A 취소 직후 location별 재고](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1220/after-cancel-a-location-stock.png)

- 1600x500, sha256 `677c19c8513133c1b0b720023df511d997af94145b04e8c283356613a1c58b9a`
- A: initial 2 / available 2 / claimed 0, B: initial 3 / available 1 / claimed 2 (A에만 restock)

### A 취소 직후: location에 도착한 restock

![A 취소 직후 restock ledger](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1220/after-cancel-a-location-restock-ledger.png)

- 1600x500, sha256 `9f63e2f271ca9cff7a401121e62cd2cc4c907a7930e2cb731e2e55d045f75a4b`
- location A 한 행(수량 2), location B 행 0건

### A 취소 직후: 환불 항목과 location

![A 취소 직후 환불 항목](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1220/after-cancel-a-refund-items.png)

- 1600x500, sha256 `493f73bac775411648ea2fba77b706cef9cbba47beec1b812e6593b4b7f84d2e`
- location A, 수량 2, 2,000원, `COMPLETED`

### 전량 환불 뒤: location별 재고

![전량 환불 뒤 location별 재고](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1220/final-location-stock.png)

- 1600x500, sha256 `f01480fce98297e5f7d3d9e9215956af05ee0cec2095f1243fffa1adca6f75cd`
- A 2/2/0/0, B 3/3/0/0

- 표 패널 4장은 캡처 시점의 DB 값이며 같은 run, 같은 SKU만 필터
- 시계열 패널은 합성 그래프 0건, 빈 구간 0건 (평탄선 구간은 위 설명)

## 검증

- 명령: `REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 SKIP_BUILD=1 bash load-tests/split-location-e2e/run-local.sh`
- 결과: `59/59 checks passed`, 종료 코드 0
- 개발 중 실행: 첫 성공 run은 49/50(실패 1건은 하네스 기대값의 배열 중첩 오류, 서비스 동작 아님), 두 번째 run은 52/52, 이후 단계(동시 3요청, 전량 환불, 5초 settle)를 추가한 최종 run이 59/59
- 하네스 변경 회귀: 장애 주입 하네스 `paypal-real-fault/run-local.sh`를 `CONDITIONS=baseline REPEAT=1`로 1회 실행했고, 공유 도구 추출 뒤에도 PAID/CAPTURED로 끝남
- 결과 파일과 로그: 저장소 미포함(`experiment-artifacts` 기준), 수치의 정본은 이 문서의 표

## 한계

- 단일 호스트, 최종 run 1회, host load1 6.93 (다른 프로젝트 컨테이너가 같은 Colima VM 사용). 시간 값은 맥락용, 결론은 건수와 불변식 기준
- 출고 이후 경로 제외: 분할 출고, 출고 뒤 부분 반품과 환불은 [EXP-182](EXP-182-post-shipment-split-location-return-e2e.md)가 같은 스택으로 검증
- location runtime 2개는 같은 호스트의 Docker 컨테이너이며 다중 호스트와 장애 주입은 제외 (장애 수렴은 [EXP-064](EXP-064-location-fault-convergence.md) 범위)
- FX는 `SYNTHETIC_FIXTURE` 고정 환율이며 BOK ECOS 실시간 환율 경로는 제외
- PayPal Sandbox 1회라 Sandbox 쪽 간헐 오류는 관측 범위 밖
- 한 order item에 location 2곳을 한 요청으로 담는 취소는 API가 허용하지 않아 시험 대상이 아님
- 수량 4와 단가 1,000원 한 가지 조합만 실행. 반올림 경계 금액은 [`PaymentLifecycleIntegrationTest`](../../atlas-application/src/test/java/com/atlas/payment/PaymentLifecycleIntegrationTest.java) 범위

## 결론

- 실제 location runtime 2개와 실제 PayPal Sandbox에서 split allocation 결제와 ADR-0158 location별 출고 전 취소가 단위 테스트와 같은 결과
- stage 7의 `split-location remote 별도` 한계 해소, 출고 이후 split-location remote 경로는 [EXP-182](EXP-182-post-shipment-split-location-return-e2e.md)가 이어서 검증
- README와 operations guide의 stage 7 상태를 `검증 완료(...)`로 변경, 남은 한계는 같은 행에 기재

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| location 2곳 분할 예약 | S1, workflow 할당 A=2/B=2, location 재고 표 | 측정 1회 |
| capture와 주문 PAID | S2, PayPal 직접 조회 | 측정 1회 |
| 취소 restock의 지정 location 한정 도착 | S4, S6, location DB ledger, GUI 표 | 측정 1회 |
| 재전송과 동시 재전송의 refund, restock 1회 생성 | S5, S6 | 측정 1회(동시 3요청) |
| 환불 합계와 capture의 일치(누적 반올림) | S7, PayPal 쪽 합 286 cents | 측정 1회(금액 한 조합) |
| 출고 이후 split remote 경로 | [EXP-182](EXP-182-post-shipment-split-location-return-e2e.md) | EXP-182 참조 |
