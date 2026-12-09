# EXP-182: 출고 이후 split-location 반품 e2e

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `S0/P0`

- 상태: 측정 완료, 실제 스택 단일 호스트, 최종 run 1회(105/105 통과)
- 날짜: 2026-12-09
- 관련: [#1226](https://github.com/Neo1228/ATLAS/issues/1226), [ADR-0061](../02-decisions/adr/ADR-0061-return-restock-source-shipment.md), [ADR-0158](../02-decisions/adr/ADR-0158-location-scoped-seller-cancellation.md), [EXP-177](EXP-177-split-location-remote-e2e.md), [EXP-054](EXP-054-location-split-allocation.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능 e2e) |
| rate | 미해당 (run당 checkout 1건, 요청 순차) |
| VU/thread | 1 (순차). 같은 검수 3요청과 서로 다른 key 반품 2요청 단계만 동시 |
| duration | 139초 (최종 run, setup부터 마지막 검증까지) |
| dataset | seller 1; SKU 1; location 2 (A=2, B=3); buyer 1; order 1 (수량 4, 단가 1,000원); shipment 2 |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | 검증 항목 105건 전부 통과 여부 |
| 한계 | 단일 호스트, 최종 run 1회, 락 획득 시 load1 13.31 (다른 에이전트 측정 직후), aiops 컨테이너 0개, PayPal Sandbox 1회 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- [EXP-177](EXP-177-split-location-remote-e2e.md)은 출고 전 취소만 실제 스택으로 검증했고 출고 이후 경로를 한계로 남김
- ADR-0061의 근거: `OrderShipmentIntegrationTest`, fake location의 `RemoteReservationCheckoutIntegrationTest`, `LocationRestockServiceImplTest` 단위 테스트 한정
- 질문: 실제 location runtime 2개와 실제 PayPal Sandbox에서 반품 restock이 출처 shipment의 location에만 도착하는가

## 가설

- H1: 분할 주문(A 2 + B 2)의 location별 출고, 배송 완료, 주문 PAID 유지. 일부만 배송 완료된 주문, 배송 중 출고분, 출고가 시작된 뒤 취소·직접 환불은 409
- H2: B 출고분 1개 반품의 restock은 B에만 도착, A 불변. A 출고분 1개 반품의 restock은 A에만 도착, B 불변
  - 판별 케이스: 환불 수량을 workflow location 순서(A 먼저)로 분배하면 B 출고분이 A로 재입고되는 결함 경로
- H3: 같은 `Idempotency-Key` 재전송, 출처 생략 재전송, 검수 재호출, 같은 검수 동시 3요청은 refund와 restock을 1회만 생성. 같은 key의 다른 수량·출처, 출고분 잔여 초과, 출처 모호, 적격 수량 소진은 409
- H4: 실행 뒤 location 재고 합 = 초기 합 − 보유 수량, PayPal refund 합 <= capture, ledger capture − refund = 남은 판매액, 중복 refund·restock 0건, payment attempt와 refund operation 종결 상태
- 반증 조건: 검증 항목 1건 이상 실패 시 해당 가설 기각, 코드 수정과 PostgreSQL 통합 테스트 회귀 추가

## 조건

- 구성: [EXP-177](EXP-177-split-location-remote-e2e.md)과 같은 스택. ATLAS 호스트 프로세스 1개(JDK 25, `atlas.order-inventory-reservation.enabled=true`, `split-allocation-enabled=true`), location runtime 2개(각자 PostgreSQL 18.6, 고정 ID `…0001`(A), `…0002`(B)), 앱 PostgreSQL 18.6, Mailpit
- PayPal: 실제 Sandbox(`api-m.sandbox.paypal.com`), stub, MockWebServer, fake provider 0건
- 구매자 승인: headless Chromium의 Sandbox 구매자 계정 로그인과 실제 PayPal 승인 화면 승인
- FX: BOK ECOS 키가 없어 `SYNTHETIC_FIXTURE` 1,400 KRW/USD 스냅샷만 DB에 삽입 (capture 286 USD cents)
- 반품 정책: 기본값(`atlas.order.return.window` 7일), 배송 완료 시각 기준 기간 내 요청
- 실행: `REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 SKIP_BUILD=1 FLOWS="flow-return.mjs" bash load-tests/split-location-e2e/run-local.sh`
- measure-lock 단독 보유, 락 획득 시 load 13.31/11.79/10.58 (1/5/15분). 직전까지 다른 에이전트의 측정이 같은 호스트에서 돌았고, 이 run 시작 전 aiops 컨테이너를 전부 중지(실행 중 aiops 컨테이너 0개)
- 하네스: [`load-tests/split-location-e2e/`](../../load-tests/split-location-e2e/) `flow-return.mjs`, 공용 도구 `stack.mjs`(EXP-177의 `flow.mjs`에서 추출)

## 시나리오와 결과

API: 출고 `POST /api/sellers/{sellerId}/orders/{orderId}/shipments`(`fulfillmentLocationId`), 배송 완료 `PUT …/shipments/{shipmentId}/delivery`, 반품 `POST /api/buyers/{buyerRef}/orders/{orderId}/returns`(`shipmentId` 선택), 수령 `PUT …/returns/{returnId}/receipt`, 권고 `POST …/returns/{returnId}/recommendation`, 검수 `PUT …/returns/{returnId}/inspection`

| 단계 | 요청 | 기대 | 결과 |
|---|---|---|---|
| S0~S2 | location A/B 재고 2/3 시딩, 수량 4 checkout, Sandbox 승인·capture | RESERVED(A 2/B 2), PAID/CAPTURED, A/B claimed 2/2, capture 286 cents, ledger 4,000원 | 통과(17건) |
| R0 | 이행 시작, 출고 전 반품, location 생략, 미할당, 할당량 초과 출고 | 200 IN_PROGRESS / 409 / 400 / 400 / 409, shipment와 return 행 0건 | 통과(6건) |
| R1 | A 출고(2개), 같은 key 재전송, 출고 시작 뒤 B 취소·직접 환불 | 200 SHIPPED(location A) / 같은 shipment / 409 / 409, 이행 PARTIALLY_SHIPPED, 재고, refund, restock 불변 | 통과(6건) |
| R2 | B 출고(2개), A만 배송 완료 뒤 반품(A분, B분), B 배송 완료·재호출, 구매자 출고 조회 | 반품 409 / 409(배송 중), 재호출 멱등, 이행 DELIVERED, 주문 PAID, 재고 불변(claim 유지) | 통과(12건) |
| R3 | B 출고분 1개 반품: 요청, 재전송, 출처 생략 재전송, 충돌, 모호, 초과, 없는 shipment 거절, 수령, 권고, 검수, 재검수, 변경 | 200 출처 B / 같은 return / 같은 return / 409 ×5 / RECEIVED / APPROVE_FULL / REFUND_RECORDED·COMPLETED / 같은 refund / 409, restock B에만 1개, A 불변, 3초 뒤 불변 | 통과(24건) |
| R4 | A 출고분 1개 반품, 같은 검수 동시 3요청 | 출처 A, 응답 200 또는 409에 200 1건 이상(실제 3건 모두 200), 같은 refund 1개, restock A에만, B 불변 | 통과(8건) |
| R5 | 잔여 초과, 출처 생략 모호, 주문 수량 전체, 배송 완료 뒤 location 취소·직접 환불 | 전부 409, return, refund, restock 불변 | 통과(7건) |
| R6 | B 출고분 나머지 1개: 권고 NOT_RETURNED, 검수 FAILED, 같은 출고분 추가 반품 | REJECT·FAILED, INSPECTION_FAILED, refund 0건, 재고 불변, 한도 소모로 추가 반품 409 | 통과(5건) |
| R7 | A 출고분 마지막 1개에 서로 다른 key 반품 2건 동시, 승자 검수 FAILED, 적격 수량 0 뒤 반품 | 200 1건 + 409 1건, return 4건, 마지막 반품 409 | 통과(4건) |
| INV | 불변식 | 아래 표 | 통과(16건) |

### 금액

| 항목 | 값 |
|---|---|
| capture | 4,000원 = 286 cents |
| 환불 2건 (B 1개, A 1개) | 각 1,000원, 합 2,000원 = 143 cents (정확한 비례값 142.86) |
| PayPal 쪽 COMPLETED refund | 2건, 합 143 cents <= capture 286 cents, 저장 operation 합과 일치 |
| PayPal capture 상태 | PARTIALLY_REFUNDED |
| ledger capture / refund | 4,000원 / 2,000원 (refund journal 2건, 차대 불균형 0) |

### location 재고

| 시점 (initial / available / reserved / claimed) | A | B |
|---|---|---|
| 시딩 | 2 / 2 / 0 / 0 | 3 / 3 / 0 / 0 |
| capture 후 (출고·배송 완료 뒤에도 같음) | 2 / 0 / 0 / 2 | 3 / 1 / 0 / 2 |
| B 출고분 반품 후 | 2 / 0 / 0 / 2 (불변) | 3 / 2 / 0 / 1 |
| A 출고분 반품 후 (최종) | 2 / 1 / 0 / 1 | 3 / 2 / 0 / 1 (불변) |

### 불변식

| 불변식 | 값 |
|---|---|
| 반품 환불마다 출처 shipment location = restock location | B→B, A→A (2건 모두 `COMPLETED`) |
| location available+reserved 합 = 초기 합 − 보유 수량 | 5 − 2 = 3 = 3 |
| location별 initial = available+reserved+claimed | A, B 모두 성립 |
| refund 요청 / payment refund operation | 2건 / 2건 COMPLETED, KRW 합 2,000원 |
| PayPal COMPLETED refund | 2건(중복 0), 합 143 cents <= 286 cents |
| location DB restock ledger (이 SKU) | A 1, B 1 |
| 반품 행 | B 환불, A 환불, B 검수 실패, A 검수 실패(동시 경쟁 승자) |
| payment attempt / 주문 / 이행 | CAPTURED (종결) / PAID / DELIVERED |
| restock 행 | 2건(A, B) 전부 COMPLETED, PENDING·NEEDS_REVIEW 0건 |
| 5초 뒤 재고, restock 키, refund, ledger | 불변 (늦은 이중 restock 0건) |

## 해석

- H1~H4 전부 통과, 코드 결함 0건, 코드 수정 0건
- 판별 케이스 통과: B 출고분 반품의 restock이 B에만 도착. workflow location 순서 분배였다면 A(먼저 할당된 location)로 갔을 경로이고, A는 반품 뒤에도 available 0, claimed 2 유지
- 이중 restock 0건: 같은 key 재전송, 출처 생략 재전송, 같은 검수 재호출과 동시 3요청, 동시 반품 2요청 뒤 location DB `inventory_reservation_restock` 합 불변
- 같은 검수 동시 3요청: 주문 행 잠금이 직렬화하고 이 run에서는 3건 모두 200, 환불과 restock은 1회. 하네스는 응답이 200 또는 409이고 200이 1건 이상이며 200 응답의 refund가 같음만 단언
- 검수 FAILED 반품도 출고분 한도를 소모(출처 B의 나머지 1개 재요청 409). ADR-0061의 "이미 요청, 반품, 환불된 수량 차감" 규칙과 일치
- 출고 이후 location 취소·직접 환불은 409(`Refunds not allowed after shipment begins`). 출고 이후 금전 경로는 반품 검수 환불 하나
- 환불 상태: 부분 환불이므로 `order_refund_request`의 `refund_status`는 PARTIALLY_RECORDED, 반품 행은 REFUND_RECORDED

## GUI

시계열 패널은 Prometheus 2초 scrape, 표 패널은 location runtime·앱 DB의 PostgreSQL datasource를 같은 Grafana(12.1.1)에 연결하고 공식 image renderer로 캡처했다. 시각은 Grafana 표시(Asia/Seoul)와 UTC를 병기한다. 모든 표 패널은 이 run의 SKU(`ret-…`)만 필터한다.

### 반품·출고 API 누적 요청

![반품·출고 API 누적 요청](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1229/return-api-requests-by-status.png)

- 1600x720, sha256 `7c6dc37f1efc2b09fede7469f162ccb007a25c9c2c799cbfaa406ddc2ccb699c`
- 2026-12-09 12:48:38–12:50:35 UTC (21:48:38–21:50:35 KST), 첫 출고 전 요청 2초 전부터
- 최종값 `POST returns` 200 7건, 409 14건, `PUT inspection` 200 7건(동시 3요청 3건 포함), 409 2건(수령 전 검수와 검수 결과 변경), `PUT receipt` 200 5건(재호출 포함), `POST shipments` 200 3건(A 출고, 재전송, B 출고), 400 2건

### 출고 직후: location별 재고

![출고 직후 location별 재고](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1229/shipped-location-stock.png)

- 1600x500, sha256 `5e3cf44b825d2a0b37201ccfc51aa6dcf5d2704b74dbe2714b3bccb851c8763e`
- A 2 / 0 / 0 / 2, B 3 / 1 / 0 / 2 (출고·배송 완료는 재고를 바꾸지 않음)

### 배송 완료 후: shipment

![배송 완료 후 shipment](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1229/final-shipments.png)

- 1600x500, sha256 `9405aae9ec202459c9ad9716557adcae5999bc1257fadb7c2a9ebec00a6a5d35`
- location A 2개 DELIVERED, location B 2개 DELIVERED

### B 출고분 반품 직후: location별 재고

![B 반품 직후 location별 재고](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1229/after-b-return-location-stock.png)

- 1600x500, sha256 `da924bbd4a353af2966cef713804bc42bcad74734b30dbb25736917e045ffce4`
- A 2 / 0 / 0 / 2 (불변), B 3 / 2 / 0 / 1 (B에만 restock)

### B 출고분 반품 직후: location에 도착한 restock

![B 반품 직후 restock](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1229/after-b-return-location-restock-ledger.png)

- 1600x500, sha256 `2acbf32358820acf363eab1d92277d387f6788fece2cd0c5b04c58bc17275b7b`
- location B 한 행(수량 1), location A 행 0건

### 최종: 반품 행

![최종 반품 행](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1229/final-returns.png)

- 1600x500, sha256 `1b87cf5c18db5b4eb950fafac4976496a008b21aa422ad0563e6b411b79239c8`
- 출처 shipment location → restock location: B→B, A→A (환불 1,000원씩 COMPLETED), 검수 실패 2건은 restock 0건

### 최종: location별 재고

![최종 location별 재고](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1229/final-location-stock.png)

- 1600x500, sha256 `5ecc3e1cfede751de19edc710df830cfd4363a5a46cf537b80b164689ee9a8e9`
- A 2 / 1 / 0 / 1, B 3 / 2 / 0 / 1

- 표 패널은 캡처 시점의 DB 값, 시계열 패널은 합성 그래프 0건, 빈 구간 0건

## 검증

- 명령: `REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 SKIP_BUILD=1 FLOWS="flow-return.mjs" bash load-tests/split-location-e2e/run-local.sh`
- 결과: `105/105 checks passed`, 종료 코드 0
- 개발 중 실행: 첫 run은 공용 도구 추출 직후 `flow.mjs`가 `sql` import 누락으로 실패(하네스 오류, 서비스 동작 아님), 이어서 `flow-return.mjs`가 같은 스택에서 `inventory_location` PK 충돌로 실패(시나리오 연속 실행 지원 누락, upsert로 수정). 두 번째 run은 `flow.mjs` 59/59 + `flow-return.mjs` 99/99, 이후 동시성 단계 2개(같은 검수 동시 3요청, 서로 다른 key 동시 반품 2요청)를 추가한 최종 run이 105/105
- `flow.mjs` 회귀: 공용 도구 추출 뒤 EXP-177 시나리오가 59/59로 통과 (같은 스택에서 이어서 실행한 run)
- 결과 파일과 로그: 저장소 미포함(`experiment-artifacts` 기준), 수치의 정본은 이 문서의 표

## 한계

- 단일 호스트, 최종 run 1회, 락 획득 시 load1 13.31 (직전 다른 에이전트 측정). 시간 값은 맥락용, 결론은 건수와 불변식 기준
- 수량 4, 단가 1,000원, 반품 수량 1 한 가지 조합. 반올림 경계 금액과 한 반품 요청에 두 shipment 걸침(한 줄에 shipment 1개 제약)은 시험 대상이 아님
- 반품 줄은 한 order item. 복수 order item, 쿠폰 할인 안분은 [`ConcurrentRefundMoneyInvariantIntegrationTest`](../../atlas-application/src/test/java/com/atlas/order/ConcurrentRefundMoneyInvariantIntegrationTest.java) 범위
- 같은 검수 동시 3요청의 응답 코드 분포는 run 1회 관측(3건 모두 200)이고 200/409 비율 미고정
- location runtime 2개는 같은 호스트의 Docker 컨테이너이며 다중 호스트와 restock 호출 장애 주입은 제외 (장애 수렴은 [EXP-064](EXP-064-location-fault-convergence.md) 범위)
- 반품 기간 경계와 검수 마감은 [`ReturnPolicy`](../../atlas-order/src/main/java/com/atlas/order/config/ReturnPolicy.java) 단위 시험 범위, 이 run은 기간 내 요청만
- 반품 권고 LLM 검토 층은 꺼짐(기본값). 규칙 결과만 사용
- FX는 `SYNTHETIC_FIXTURE` 고정 환율이며 BOK ECOS 실시간 환율 경로는 제외
- PayPal Sandbox 1회라 Sandbox 쪽 간헐 오류는 관측 범위 밖
- V72 이전 `shipment_id` NULL 반품 행(ADR-0061 항목 6): 이 run의 생성 0건

## 결론

- 실제 location runtime 2개와 실제 PayPal Sandbox에서 분할 출고 이후 반품 restock이 출처 shipment의 location에만 도착. ADR-0061 항목 3, 4와 같은 결과
- stage 7의 `출고 이후 split-location remote 반품·환불 제외` 한계 해소
- README와 operations guide의 stage 7 상태, ADR-0061, ADR-0158 검증 행 갱신
- traffic inventory 집계 갱신: 실험 파일 172건, rate 미기록 94건(기존 93건), VU 미기록 74건(기존 73건)

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| location별 출고와 배송 완료, 출고 규칙 거절 | R0~R2, 재고 표(claim 유지) | 측정 1회 |
| 반품 restock의 출처 shipment location 한정 도착 | R3, R4, INV, location DB ledger, GUI 표 | 측정 1회 |
| 재전송, 재호출, 동시 검수의 refund와 restock 1회 생성 | R3, R4 | 측정 1회(동시 3요청 1회) |
| 한도 초과, 출처 모호, 미배송, 출고 뒤 취소와 환불 거절 | R0~R3, R5~R7 | 측정 1회 |
| 환불 합계 <= capture, ledger 순합 일치 | INV, PayPal 직접 조회 | 측정 1회(금액 한 조합) |
| 다중 order item, 반올림 경계, 장애 주입 | 시험 0건 | 범위 밖(한계 절) |
