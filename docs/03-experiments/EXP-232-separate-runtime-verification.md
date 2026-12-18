# EXP-232: 분리 JVM과 DB runtime 정지와 복구 e2e

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `S0/P0`

- 상태: 측정 완료, 실제 스택 단일 호스트, 최종 run 1회(4개 시나리오 215/215 통과)
- 날짜: 2026-12-18
- 관련: [#1363](https://github.com/Neo1228/ATLAS/issues/1363), [#1364](https://github.com/Neo1228/ATLAS/issues/1364), [ADR-0216](../02-decisions/adr/ADR-0216-remaining-boundary-classification-and-execution-units.md), [ADR-0220](../02-decisions/adr/ADR-0220-separate-runtime-execution-result.md), [ADR-0208](../02-decisions/adr/ADR-0208-checkout-payment-result-process-manager.md), [ADR-0219](../02-decisions/adr/ADR-0219-cross-module-transaction-split.md), [EXP-177](EXP-177-split-location-remote-e2e.md), [EXP-182](EXP-182-post-shipment-split-location-return-e2e.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능 e2e) |
| rate | 미해당 (시나리오당 checkout 1~2건, 요청 순차) |
| VU/thread | 1 (순차). 취소 key 재호출만 같은 key 순차 2회 |
| duration | 결제 시나리오 약 70~80초, 정지 시나리오 약 126초(setup부터 마지막 검증까지) |
| dataset | seller 시나리오당 1~2, location 2(A=2, B=3), 구매 수량 4, 단가 1,000원 |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | 검증 항목 215건 전부 통과 여부 |
| 한계 | 단일 호스트, 최종 run 1회, 시작 시 host load1 기록 0건, PayPal Sandbox 1회 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- [ADR-0216](../02-decisions/adr/ADR-0216-remaining-boundary-classification-and-execution-units.md) 한계 절: "별도 JVM과 DB 기동, 중지, rollback 시험은 본 PR에서 신규 실행 0건"
- 실행 단위 조건표의 독립 DB 후보 중 `inventory-location`은 이미 별도 JVM과 별도 PostgreSQL 형태로 운영
- 질문 1: location runtime(JVM과 전용 PostgreSQL)을 checkout 도중 정지했다가 시작하면 checkout이 중복 capture와 환불 없이 수렴하는가
- 질문 2: 그 경로에서 앱의 교차 모듈 transaction이 늘어나지 않는가

## 가설

- H1: 기존 3개 시나리오(출고 전 취소, 출고 이후 반품, 승인 뒤 B 정지)가 실제 PayPal Sandbox와 별도 runtime 2개에서 모두 통과
- H2: 결제 전 checkout에서 B의 JVM과 DB를 둘 다 정지해도 취소와 만료 outcome이 `REMOTE_RELEASE` 단계에서 대기하다가 B 시작 뒤 재고 원복과 함께 종결
- H3: 위 경로에서 PayPal 호출, capture, 환불, 정산 분개 0건, 같은 취소 key 재호출의 이중 해제 0건
- H4: 정지 구간의 앱 DB transaction 나이가 원격 호출 대기만큼 늘지 않는 구조(원격 호출의 앱 transaction 밖 실행)
- 반증 조건: 검증 항목 1건 이상 실패 시 해당 가설 기각

## 조건

- 구성: ATLAS 호스트 프로세스 1개(JDK 25, `atlas.order-inventory-reservation.enabled=true`, `split-allocation-enabled=true`), location runtime 2개(각자 PostgreSQL 18.6), 앱 PostgreSQL 18.6, Mailpit
  - location runtime과 PostgreSQL은 Docker 컨테이너, 호스트 포트로 앱과 통신(실제 HTTP)
- PayPal: 실제 Sandbox(`api-m.sandbox.paypal.com`), stub, MockWebServer, fake provider 0건
- 구매자 승인: headless Chromium의 Sandbox 구매자 계정 승인
- FX: `SYNTHETIC_FIXTURE` 1,400 KRW/USD 스냅샷(BOK ECOS 키 부재, [EXP-177](EXP-177-split-location-remote-e2e.md)과 동일)
- 정지 방식: `docker stop -t 0`(SIGKILL), 정지 순서는 location B JVM, B PostgreSQL, 시작 순서는 B PostgreSQL(`pg_isready` 확인), B JVM(토큰 없는 요청 401 확인)
- 정지 시나리오 정지 구간: `DOWN_S=20`초(최종 run), 같은 시나리오 `DOWN_S=90`초 단독 run 1회, 앱 JVM과 location A는 정지 0건
- 실행: `REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 SKIP_BUILD=1 FLOWS="flow.mjs flow-return.mjs flow-location-outage.mjs flow-location-stop-release.mjs" bash load-tests/split-location-e2e/run-local.sh`(같은 스택에서 순서대로 실행)
- `measure-lock` 단독 보유. 시작 시점 load1 기록 0건, 실행 중 다른 에이전트의 부하 프로세스가 호스트 load1을 올렸을 가능성이 있어 시간 값은 맥락용
- 하네스: [`load-tests/split-location-e2e/`](../../load-tests/split-location-e2e/), 신규 시나리오 `flow-location-stop-release.mjs`

## 시나리오와 결과

### 기존 3개 시나리오

| 시나리오 | 검증 항목 | 통과 | 내용 |
|---|---|---|---|
| `flow.mjs`(EXP-177) | 59 | 59 | 분할 예약, capture, A 전량 취소, replay와 충돌, B 부분 취소(같은 key 동시 3요청), 남은 수량 취소, 불변식 |
| `flow-return.mjs`(EXP-182) | 105 | 105 | 출고 규칙 거절, A와 B 출고, 배송 완료, 반품 요청과 검수와 환불, 한도 초과, 출처 모호, 출고 뒤 취소 거절, 검수 실패 |
| `flow-location-outage.mjs` | 11 | 11 | 승인 뒤 B JVM 정지, 승인 return은 `PAYMENT_PENDING/AUTHORIZED`, B 시작 뒤 PAID 수렴 |

- 단계별 건수: `flow.mjs`는 INV 10, S0 2, S1 6, S2 9, S3 3, S4 10, S5 6, S6 6, S7 7
- `flow-return.mjs`는 INV 16, R0 6, R1 6, R2 12, R3 24, R4 8, R5 7, R6 5, R7 4, S0 2, S1 6, S2 9
- `flow-location-outage.mjs` 수렴 항목(O4): payment_attempt CAPTURED, PayPal capture COMPLETED 정확히 1건, workflow CLAIMED, location A와 B의 claimed=할당과 reserved 0, ledger capture 분개 합=결제 금액과 불균형 0
- 승인 return 시점 B 정지: return 응답까지 2.1초, 응답 상태 `PAYMENT_PENDING/AUTHORIZED`(PAID 아님)
- 정지에서 PAID까지 43.2초, B 시작 stamp에서 PAID까지 18.0초(`DOWN_S=15`), location 명령 2건

### 정지 시나리오(신규)

시나리오마다 새 seller, SKU, 분할 checkout(A 2, B 2)을 만들고 결제는 제출하지 않음(PayPal 호출 0건이 기대값)

| 단계 | R1 취소 | R2 만료 |
|---|---|---|
| 트리거 | B 정지 뒤 구매자 `POST /api/checkouts/{id}/cancel` | B 정지 뒤 `purchase_order.checkout_expires_at`을 과거로 변경, 만료 sweep(poll 1초)이 처리 |
| process outcome | `CANCELLED` | `EXPIRED` |
| 정지 중 응답 | HTTP 200, `CANCEL_PENDING`, 122 ms | 미해당(sweep) |
| 정지 구간(20초) checkout 상태 | `CANCEL_PENDING` 유지(표본 7회) | `CANCEL_PENDING` 유지(표본 7회) |
| 정지 구간 process 행 | `PENDING`, 완료 단계 0, `attempts=0`, `REMOTE_RELEASE_PENDING` | 동일 |
| 필요 단계 값 | 78(`REMOTE_RELEASE` 64, `FINALIZE` 8, `COUPON` 4, `INVENTORY` 2) | 78 |
| B 시작 후 수렴 | checkout, order `CANCELLED`, process `DONE`(78/78) | checkout, order `EXPIRED`, process `DONE`(78/78) |
| B runtime 준비 후 수렴까지 | 5.8초 | 4.6초 |
| 정지 시작에서 수렴까지(B 시작 대기 포함) | 74.9초 | 40.0초 |
| workflow 상태 | `CANCELLED` | `CANCELLED` |
| location A, B 재고 | available=초기, reserved=claimed=0 | 동일 |
| B reservation 행 | 정지 전후 행 수 동일, `RESERVED`/`CLAIMED` 0 | 동일 |
| `payment_attempt` | `CAPTURED` 아님, provider 주문 ID와 capture ID 0건 | 동일 |
| 환불, 분개 | `payment_refund_operation` 0, `order_refund_request` 0, `settlement_journal` 0 | 동일 |
| 같은 취소 key 재호출 | HTTP 200 `CANCELLED`, 재고 불변 | 미해당 |

- 검증 항목 40건(R1 21, R2 18, 교차 transaction 표집 X1 1), 통과 40
- 정지 시작에서 시작 명령 완료까지는 R1 69초, R2 35.5초(`DOWN_S` 20초에 PostgreSQL과 JVM 부팅 대기 약 49초와 약 15초가 더해짐), B runtime 준비 뒤 수렴은 5.8초와 4.6초
- 정지 구간에 process의 `attempts`가 0으로 유지된 것은 `defer`가 `claim`이 올린 횟수를 되돌리기 때문(코드: `CheckoutPaymentProcessRepository.defer`의 `attempts = GREATEST(attempts - 1, 0)`)
  - 재시도 한도(`max-attempts` 8, 지수 backoff 합 약 64초)는 `fail` 경로에만 적용되고 `REMOTE_RELEASE_PENDING` 대기는 적용 대상 아님

### 정지 90초 변형

- 같은 시나리오를 `DOWN_S=90`으로 단독 실행(별도 스택, 호스트 load1이 높은 구간, 종료 시점 load 평균 16.7/34.3/54.3)
- 결과: 40/40 통과, 종료 코드 0, 표집 589회 중 transaction 나이 최댓값 39 ms
- 정지 구간 표집 42회(R1) 모두 process `attempts=0`, `PENDING`, `REMOTE_RELEASE_PENDING`, 90초 동안 `FAILED` 전이 0건(재시도 한도 합계 약 64초를 넘긴 구간)
- B runtime 준비 뒤 수렴까지 R1 48.4초, R2 47.5초(20초 정지는 5.8초와 4.6초)
  - 정지가 길수록 수렴이 늦었으나 원인 분리 0건(호스트 부하, 원격 명령의 자체 backoff 중 어느 쪽인지 미구분)
- 같은 조건의 첫 시도는 도구 시간 제한으로 중단되어 집계 제외(정지 구간 3항목만 통과 확인, 시작 뒤 수렴 관측 0건), 남은 프로세스와 컨테이너 수동 정리

## 교차 모듈 transaction

| 관측 | 값 | 방법 |
|---|---|---|
| 정적: 교차 모듈 호출 transaction 영역 | order 156영역 중 4, application 16영역 중 4, inventory-location 11영역 중 0, 나머지 0 | `python3 scripts/coupling-audit.py tx-static`(main `09f5f96b`) |
| 정적: 이 경로의 클래스 | 위 8영역에 `CheckoutPaymentProcessServiceImpl`과 location 관련 클래스 0건 | 같은 출력에서 `location`, `CheckoutPaymentProcess` 검색 |
| 동적: 앱 DB transaction 나이 최댓값 | 40 ms(252회 표집, 1,500 ms 이상 0회) | `pg_stat_activity`를 0.5초 간격으로 표집, 정지 구간 포함 |

- 정적 8영역의 내용: order 4건은 응답 record 접근자(`PaymentResponse.attemptId`, `state`)이고 application 4건은 `PayoutDispatchApprovalCommitService`의 settlement 호출([ADR-0219](../02-decisions/adr/ADR-0219-cross-module-transaction-split.md) 측정과 같은 값)
- 이 경로가 원격 호출(`LocationReservationService.cancel`)을 부르는 지점은 `CheckoutPaymentProcessServiceImpl.process`의 단계 루프이며 `TransactionTemplate` 안이 아님(`finalizeCheckout`과 `markInventoryClaimPending`만 transaction)
- 동적 표집의 한계: 정지한 컨테이너는 연결을 즉시 거절하므로 원격 호출이 transaction 안에 있었다면 붙잡는 시간이 짧아 표집에서 놓칠 가능성 존재. 표집은 보조 관측, 근거는 정적 건수와 코드 읽기

## 해석

- H1 지지: 기존 3개 시나리오 175항목 모두 통과, 하네스 변경 뒤에도 같은 결과
- H2 지지: 취소와 만료 2종 outcome 모두 B JVM과 DB를 정지한 동안 종결하지 않고 대기, B 시작 뒤 같은 process 행이 `DONE`으로 수렴
- H3 지지: 두 시나리오 모두 PayPal 호출 0건(결제 시도 `NOT_STARTED`), 환불과 분개 0건, 취소 key 재호출 뒤 재고 불변
- H4 부분 지지: 정적 영역 수와 코드 구조가 근거, 동적 표집은 약한 보조 증거
- 승인 뒤 정지(`flow-location-outage.mjs`)는 결제가 이미 있는 경로의 짝: PAID를 선언하지 않고 승인을 유지한 채 대기하다가 B 시작 뒤 capture 1건으로 수렴
- 두 경로의 공통 설계: 원격 claim 또는 release가 불확실하면 결과를 확정하지 않고 같은 reservation ID로 재시도

## GUI

패널 PNG는 같은 스택의 Grafana와 공식 image renderer로 만든 로컬 파일이며 이 PR에 포함하지 않고 게시 단계에서 올림

- `exp232-stop-release-location-stock.png`: 정지 시나리오 종료 시점의 location별 재고 표. 이번 시나리오의 SKU 2개(`...stop-release-sku-1`, `...sku-2`)는 A=2, B=3 available에 reserved와 claimed 0으로 원복, 같은 스택의 앞 시나리오 SKU 행도 함께 표시(결제 완료 SKU는 A와 B 각각 claimed 2)
- `exp232-outage-location-stock.png`: 승인 뒤 정지 시나리오 종료 시점의 재고 표. claim이 남은 행은 A와 B 각각 claimed 2, reserved 0이고 취소된 SKU는 available 전량

## 검증

- 1차 전체 run: `flow.mjs` 59/59, `flow-return.mjs` 105/105, `flow-location-outage.mjs` 11/11, `flow-location-stop-release.mjs` 38/40
  - 실패 2건은 하네스 기대값 오류: B reservation 잔존 검사가 앞 시나리오의 `CLAIMED` 3건(결제 주문)까지 세었음, 서비스 동작 아님
  - 검사 범위를 이 시나리오의 `order_id` reservation으로 한정하는 수정
- 정지 시나리오 단독 첫 실행(새 스택): 40/40
- 정지 시나리오 `DOWN_S=90` 단독 실행: 40/40(첫 시도는 도구 시간 제한으로 중단, 재실행 통과)
- 2차 전체 run(최종): 59/59, 105/105, 11/11, 40/40, 종료 코드 0
- 하네스 변경 범위: 시나리오 파일 1개 추가(`flow-location-stop-release.mjs`), 기존 시나리오와 `run-local.sh`, `stack.mjs` 변경 0건
- 결과 파일과 로그: 저장소 미포함(실험 산출물 커밋 기준), 수치의 정본은 이 문서의 표

## 한계

- 단일 호스트, 최종 run 1회, Sandbox 1회라 간헐 오류 관측 범위 밖
- 시작 시점 load1 기록 0건. 같은 호스트의 다른 에이전트 프로세스가 CPU를 쓰는 구간이 있어 시간 값(수렴 4.6~74.9초, 90초 변형 142.6~142.7초)은 맥락용이고 결론은 건수와 상태 기준
- 정지 시간 조건은 20초와 90초 2가지, 정지 중 요청량은 checkout 1건뿐이라 대량 대기 큐의 수렴 시간 주장 0건
- 정지 대상은 location B 하나, location A와 앱 JVM 정지 0건. 앱 JVM kill은 [EXP-186](EXP-186-saga-crash-point-enumeration.md) 범위
- `docker stop -t 0`은 연결 거절 즉시 응답이라 네트워크 단절(응답 없이 읽기 timeout 2초까지 대기하는 경로)은 이 시나리오의 범위 밖
- 만료(R2)는 만료 시각을 DB에서 과거로 바꾼 픽스처이고 만료 전이는 앱의 sweep이 수행. 실제 대기로 TTL이 지나는 경로 실행 0건
- 결제가 시작된 뒤 B의 DB까지 정지하는 조합 실행 0건(승인 뒤 정지 시나리오는 B JVM만 정지)
- rollback 경로 중 "location 비활성화와 앱 내부 claim으로 복귀"(`atlas.order-inventory-reservation.enabled=false`) 실행 0건, 이 시나리오가 확인한 것은 정지와 재시작 수렴
- 동적 transaction 표집은 0.5초 간격이고 거절이 즉시 일어나는 정지 방식이라 약한 증거
- 한 구성(수량 4, 단가 1,000원, location 2곳)만 실행

## 결론

- 별도 JVM과 별도 PostgreSQL로 뜬 location runtime은 checkout 도중 SIGKILL 정지 뒤에도 같은 reservation ID로 취소, 만료, 결제 claim 경로가 중복 capture와 환불 없이 수렴
- 정지 구간에 checkout은 종결을 선언하지 않고 `CANCEL_PENDING` 또는 `PAYMENT_PENDING`에 머묾
- 교차 모듈 transaction 정적 건수는 8영역이며 이 경로의 클래스는 0건
- 결정은 [ADR-0220](../02-decisions/adr/ADR-0220-separate-runtime-execution-result.md)

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| 별도 runtime 2개와 실제 Sandbox에서 출고 전 취소, 출고 이후 반품 통과 | `flow.mjs` 59/59, `flow-return.mjs` 105/105 | 측정 1회 |
| 승인 뒤 B JVM 정지에도 capture 1건, PAID 수렴 | `flow-location-outage.mjs` 11/11, O4 | 측정 1회 |
| B의 JVM과 DB 정지 중 취소는 종결하지 않고 시작 뒤 `CANCELLED`로 수렴 | R1 21항목, process 행 `PENDING`에서 `DONE` | 측정 1회(`DOWN_S=20`), 90초 변형 1회 |
| 같은 경로의 만료는 `EXPIRED`로 수렴 | R2 18항목 | 측정 1회(만료 시각 픽스처) |
| 해제 경로에서 PayPal 호출, capture, 환불, 분개 0건 | R1, R2의 `payment_attempt`, 환불, 분개 항목 | 측정 1회 |
| 취소 key 재호출의 이중 해제 0건 | R1 재호출 2항목 | 측정 1회 |
| 이 경로의 교차 모듈 transaction 0건 | `tx-static`(order 4, application 4, 이 경로 클래스 0), 코드 읽기, 표집 최댓값 40 ms | 정적 건수와 코드, 동적은 보조 |
| 네트워크 단절, 앱 JVM 정지, 내부 claim 복귀 | 실행 0건 | 범위 밖(한계 절) |

## 검증 상태

- 실행: 4개 시나리오 215/215 통과(최종 run 1회), 1차 run의 38/40은 하네스 검사 범위 오류로 수정 뒤 재실행, 정지 90초 변형 40/40
- 범위: location B의 JVM과 PostgreSQL SIGKILL 정지와 시작, 취소와 만료와 결제 claim 3종 경로
- 실행 0건: 네트워크 단절, 앱 JVM 정지, location A 정지, `enabled=false` 복귀, 실제 TTL 만료 대기
- 시간 값: 시작 load1 기록 0건이라 맥락용
- 증거: Grafana 재고 표 PNG 2장은 로컬 파일, 게시는 PR 단계
