# EXP-234: Kafka 환불, 주문 결제, 포화 검증

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU 2~24(worker), S/P `S0/P0`
- 상태: 측정 완료, 실제 PayPal Sandbox, 단일 호스트, 시나리오별 run 1~4회, 검증 항목 전부 통과(포화 run의 오류 비율 항목 3건은 실패로 기록, 한계 절 참고)
- 날짜: 2026-12-18
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [#1363](https://github.com/Neo1228/ATLAS/issues/1363), [#1364](https://github.com/Neo1228/ATLAS/issues/1364), [EXP-233](EXP-233-real-paypal-load-and-fault.md), [EXP-231](EXP-231-process-manager-cutover-load.md), [ADR-0214](../02-decisions/adr/ADR-0214-refund-result-event-shadow-reconciliation.md), [ADR-0157](../02-decisions/adr/ADR-0157-load-shedding.md), [runbook](../02-decisions/eda-cutover-runbook.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능 검증과 소규모 부하) |
| rate | 미해당 (Sandbox rate limit 보호를 위해 worker 수를 단계별로 고정, 요청 속도 지정 0건) |
| VU/thread | Kafka와 주문 단위 결제는 worker 2~3, 포화는 단계별 worker 3, 6, 12, 24(또는 2, 3, 4, 6) |
| duration | Kafka run당 약 2분, 주문 단위 결제 약 30초, 포화는 단계당 20초 고정 |
| dataset | Kafka 단계 주문 20건과 환불 10건, campaign 주문 6건과 환불 2건, 이전 release 주문 4건과 환불 2건, SKU 1개, 단가 1,000원, 수량 1 |
| 공식 | 공식 미적용 (용량 산출 0건) |
| 판정 | 검증 항목 통과 여부(중복 0, 수렴, 정체 행 0), 포화는 오류 비율 1% 이하 |
| 한계 | 단일 호스트, 시나리오별 1~4회, 구매자 승인은 headless Chromium, 호스트 load1 오염 run 존재 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- [EXP-233](EXP-233-real-paypal-load-and-fault.md)의 실행 0건 항목 4종을 같은 하네스로 채움
- 질문 1: 환불 command outbox와 환불 결과 event outbox를 Kafka로 돌릴 때 실제 Sandbox 환불에서 중복 0, 두 outbox 소진, shadow 대사 finding 0이 성립하는가. Kafka broker를 15초 멈춰도 같은가
- 질문 2: 주문 단위 결제 경로(campaign ticket 주문, `order_payment_process`)가 실제 Sandbox capture와 환불에서 중복 없이 `DONE`으로 수렴하는가
- 질문 3: 이전 release(`b2525611`)에서 세 payment-process flag를 false로 둔 단일 transaction 경로가 새 DB에서 같은 흐름을 통과하는가
- 질문 4: 결제 제출까지의 앱 소유 구간은 worker 수를 올리면 어느 지점에서 처리량이 꺾이거나 오류가 시작되는가

## 가설

- H1: Kafka 경로 환불 10건에서 Sandbox 환불 객체 수가 요청 수와 같고 두 outbox 10행이 `DONE`, DLQ 0건, consumer lag 0, 대사 finding 0. broker pause 구간의 환불도 같은 불변식 유지
- H2: campaign 주문 6건이 capture 중복 없이 `PAID`와 `order_payment_process` `DONE`으로 수렴, 주문 환불도 수렴
- H3: flag false 이전 release 경로에서 주문 4건과 환불 2건 수렴, 세 process 표 행 0
- H4(반증 가능 형태): 결제 제출 처리량은 Sandbox 응답 시간에 묶여 worker 수에 비례해 오르다 Sandbox 한도에서 정지
- 반증 조건: 검증 항목 1건 이상 실패 시 해당 가설 기각

## 조건

- 구성: [EXP-233](EXP-233-real-paypal-load-and-fault.md)과 동일. 호스트 ATLAS 1개(JDK 25), 앱 PostgreSQL 18.6, Mailpit, 모놀리스 재고, 실제 Sandbox 직접 연결, 구매자 승인은 headless Chromium, FX는 `SYNTHETIC_FIXTURE` 1,400 KRW/USD
- Kafka(`KAFKA=1`): Apache Kafka 3.9.1 단일 broker(KRaft), topic 4개(`atlas.refund.events`, `atlas.payment.events`와 각 `.dlq`) partition 3, replication 1, 광고 주소는 호스트 JVM이 붙는 loopback 포트
- Kafka flag: `ATLAS_REFUND_OUTBOX_ENABLED`, `ATLAS_REFUND_OUTBOX_RELAY_ENABLED`, `ATLAS_REFUND_OUTBOX_CONSUMER_ENABLED`, `ATLAS_PAYMENT_OUTBOX_ENABLED`, `ATLAS_PAYMENT_OUTBOX_RELAY_ENABLED`, `ATLAS_PAYMENT_OUTBOX_CONSUMER_ENABLED`, `ATLAS_REFUND_RESULT_EVENT_ASYNC_DELIVERY` 전부 true, 나머지 relay와 consumer 설정은 `application.yml` 기본값(send timeout 10초, lease 30초)
- shadow 대사 scanner: `ATLAS_RECONCILIATION_SCANNER_ENABLED=true`, 초기 지연 10초, 주기 5초, 결과 event stale 기준은 기본 5분
- 현재 jar: `bootJar`, sha256 `f356c767e73ed3889b669cca15a31a6baf59f4cf05b269c5a5346b1a99ae9ad1`([EXP-233](EXP-233-real-paypal-load-and-fault.md)과 같은 값)
- 이전 release jar: `b2525611` 기준 `bootJar -x test`, sha256 `9ed80e7cdcf743e82aebc3d2bc9e1b7094b1de8e7e719b8a2dbfb143c81c293f`([EXP-233](EXP-233-real-paypal-load-and-fault.md)이 재빌드로 일치를 확인한 jar를 재사용)
- 하네스: [`load-tests/paypal-real-load/`](../../load-tests/paypal-real-load/)에 단계 `kafka`, `orderpay`, `saturation`과 `KAFKA=1`, `FLAG_OFF=1`, `APP_EXTRA_ENV_ADD`를 추가, 단계별 변수는 [REAL_PROVIDER.md](../../load-tests/REAL_PROVIDER.md) 참고
- 포화 단계의 앱 설정: 구매자별 열린 checkout 한도 1과 예약 수량 한도 50이 반복 checkout을 막으므로 `ATLAS_CHECKOUT_BUYER_LIMIT_OPEN_CHECKOUTS`와 `ATLAS_CHECKOUT_BUYER_LIMIT_RESERVED_UNITS`를 100000으로 올림(이 시험에서만), 초기 재고 20000
- 시각 기준: 시작 load1 8 미만이면서 run 중 12 이하인 run만 시간 값의 근거, 나머지는 맥락용(중복과 수렴 같은 불변식은 그대로 근거)

## Kafka 경로 결과

`PHASES=kafka KAFKA_ORDERS=20 KAFKA_REFUNDS=10 KAFKA_PAUSE_SECONDS=15 CONCURRENCY=3`, run 2회(`kafka1`, `kafka2`)와 하네스 확인용 소형 run 1회(주문 4건, 환불 2건, pause 8초, 14/14 통과)

### 진행 순서

- 주문 20건을 worker 3개로 결제하고 `PAID` 수렴 확인
- 대조 wave: 환불 5건을 장애 없이 요청, 두 outbox `DONE`까지 대기
- 장애 wave: 환불 5건을 동시에 요청하고 provider 호출 claim(`payment_refund_operation.provider_call_claim_until`)이 DB에 잡힌 순간 Kafka 컨테이너를 15초 `docker pause`
- 두 run 모두 claim 확인까지 0.20~0.21초, pause 시점 상태는 환불 outbox `PUBLISHED` 5행, 결과 event outbox 0행, 완료된 환불 0건(환불 command event는 이미 소비되어 provider 호출이 진행 중인 시점)

### 수치

| 항목 | `kafka1` | `kafka2` |
|---|---|---|
| 측정 시작 load1, run 중 최대 | 6.93, 9.22 | 4.51, 9.92 |
| 주문 20건 | 전부 `PAID`, 오류 0, 92.5초 | 전부 `PAID`, 오류 0, 78.5초 |
| 환불 요청 API p50(ms), 대조 wave | 101(최대 221) | 103(최대 214) |
| 환불 요청 API 장애 wave | HTTP 200 5건, 227 ms | HTTP 200 5건, 106~235 ms |
| 환불 요청부터 두 outbox `DONE`까지, 대조 wave | 2.6~6.3초(p50 5.6) | 2.5~5.7초(p50 4.8) |
| 같은 수렴, 장애 wave | 15.6~24.9초(p50 21.2) | 15.6~22.1초(p50 18.9) |
| 장애 wave unpause 뒤 수렴 | 0.3, 3.8, 5.8, 7.6, 9.6초 | 0.3, 2.1, 3.5, 5.2, 6.7초 |
| 장애 wave 재시도 | 0건(재시도 없이 수렴 5건) | 0건 |
| Sandbox capture 객체 | 주문 20건 전부 정확히 1건 | 동일 |
| Sandbox 환불 객체 | 10건(주문당 1건), 2건 이상 0 | 동일 |
| DB 중복 4종 | 전부 0 | 전부 0 |
| `refund_payment_outbox` | 10행 `DONE`, 재시도 표시(`attempts` 2 이상) 0행 | 동일 |
| `payment_refund_result_outbox` | 10행 `DONE`, 재시도 표시 0행 | 동일 |
| 종료 뒤 `PENDING` 행, `FAILED` 행 | 0, 0 | 0, 0 |
| DLQ topic record(refund, payment) | 0, 0 | 0, 0 |
| consumer group lag(refund, payment) | 0, 0(partition 할당 3, 3) | 0, 0 |
| 대사 finding `REFUND_RESULT_EVENT_NOT_DELIVERED`, `REFUND_RESULT_OUTBOX_ORDER_MISMATCH` | `reconciliation_finding` 0행, 직접 SQL 불일치 0 | 같음, scanner 실행 26회 |
| topic 끝 offset 합(refund, payment) | 10, 11 | 10, 11 |
| 검증 | 14/14 통과 | 14/14 통과 |

- topic 덤프(`kafka2`): refund topic은 record 10개에 event-id 10개, payment topic은 record 11개에 event-id 10개로 같은 event-id가 partition 0의 offset 1과 2에 두 번 발행
- 중복 발행은 consumer inbox가 흡수(payment consumer `duplicate` 처리 1회, 주문 환불 결과 반영과 Sandbox 환불 객체 수에 영향 0). `kafka1`도 payment topic offset 합이 11이라 같은 모양이나 덤프 기록 0건
- 중복 발행의 원인은 확정 0건; 가설: 브로커 pause 중 relay 전송이 send timeout(10초)을 넘겨 실패 처리된 뒤 재전송되면서 첫 전송분이 이미 기록된 상태로 추정. 환불 outbox의 `attempts`는 실패 시 1 줄이는 구현이라 재시도 여부가 이 열에 기록되지 않는 구조
- 앱 로그의 Kafka 관련 경고는 `kafka2`에서 2줄(내용 제외), 소형 run에서 `Sender`가 `produce response ... retrying`을 남김
- 같은 수의 환불을 동기 경로로 돌린 [EXP-233](EXP-233-real-paypal-load-and-fault.md)은 요청 API p50 2,313 ms(PayPal 호출 포함)에 수렴 2,366 ms, Kafka 경로는 요청 API가 약 0.1초로 줄고 수렴은 약 5초로 늘어남. relay와 consumer의 poll 간격이 더해진 값이고 Kafka 경로가 같은 환불 수에서 더 느리게 끝난다는 뜻이므로 지연 개선 주장 0건

## 주문 단위 결제 경로 결과

- 흐름: 판매자 SKU admission policy 설정, campaign 생성과 open, 구매자 대기열 참가(`POST /api/campaigns/{id}/tickets`), ticket으로 주문 시작(`POST .../tickets/{ticketId}/checkout`), 결제 제출(`POST /api/orders/{id}/payment`), 구매자 승인, 승인 return(`GET /api/orders/{id}/payment/return`, 실제 capture), 판매자 환불
- 이 경로가 `order_payment_process`를 쓰는 유일한 HTTP 흐름(checkout 경로는 `checkout_payment_process`만 사용). `OrderServiceImpl`의 `completePaymentApproval`과 `reconcilePayment`와 `cancel`이 `paymentProcess.schedule`을 호출
- 실행 `orderpay1`: 주문 6건, 환불 2건, worker 3, 측정 시작 load1 7.97, run 중 7.27~8.54

| 구간 | n | p50(ms) | p95(ms) |
|---|---|---|---|
| ticket 참가, 주문 시작, FX fixture | 6 | 369 | 663 |
| 결제 제출(실제 PayPal 주문 생성 포함) | 6 | 1,380 | 2,110 |
| 구매자 승인(headless Chromium, 앱 밖) | 6 | 6,875 | 7,507 |
| 승인 return(실제 PayPal capture 포함) | 6 | 4,542 | 4,964 |
| capture 응답 뒤 `PAID`와 process `DONE`까지 | 6 | 108 | 153 |
| 환불 요청 API(실제 PayPal 환불 포함) | 2 | 2,146 | 2,239 |

- 주문 6건 전부 HTTP 200, 오류 0, 승인 재시도 0, 대기열 참가 시 ticket 상태 전부 `CHECKOUT_ACTIVE`
- `order_payment_process`: 6행 전부 `DONE`, outcome `PAID`, `attempts` 최대 1, 단계 31/31 완료, `checkout_payment_process` 0행
- Sandbox capture 객체 주문 6건 전부 정확히 1건, 환불 객체 2건(주문당 1건), DB 중복 4종 전부 0, 종료 뒤 `PENDING`과 `FAILED` 0
- 환불 2건 최종 상태 `COMPLETED/DONE/COMPLETED`(order refund, refund process, payment refund operation). 이 환불은 `checkoutId`가 없는 주문 기준 준비 경로(`prepareRefundOrder`)를 지남
- backlog 표본 최대: `order_payment_process` `PENDING` 1행, 나머지 0
- 검증 9/9 통과
- ticket 최종 상태 관찰은 하네스 결함으로 불완전: 다른 구매자 token으로 조회한 4건이 403, 본인 token으로 조회한 2건이 `CHECKOUT_SUBMITTED`. 같은 조회를 구매자별 token으로 고친 하네스로 재실행한 결과는 아래 "후속 run" 항목 참고
- 하네스 이력: 첫 소형 run(`smoke-orderpay1`)은 admission policy 없이 참가를 요청해 HTTP 400(`Seller-SKU admission policy is not configured`)으로 중단, policy 설정을 하네스에 넣은 소형 run(`smoke-orderpay2`, 주문 2건과 환불 1건)이 9/9 통과

## flag false 이전 release 결과

- 실행 `flagoff1`: `b2525611` jar, `ATLAS_CHECKOUT_PAYMENT_PROCESS_ENABLED=false`, `ATLAS_ORDER_PAYMENT_PROCESS_ENABLED=false`, `ATLAS_REFUND_PAYMENT_PROCESS_ENABLED=false`, 새 DB, 주문 4건과 환불 2건(worker 2), 측정 시작 load1 6.93, run 중 6.90~7.39

| 항목 | 값 |
|---|---|
| 주문 4건 | 전부 `PAID`, 오류 0, 승인 재시도 0 |
| 승인 return(capture 포함) p50(ms) | 4,214 |
| capture 응답 뒤 `PAID`까지 p50(ms) | 61 |
| 환불 2건 | HTTP 200, `COMPLETED`, 환불 요청 API p50 2,140 ms |
| 세 process 표(`checkout_payment_process`, `order_payment_process`, `refund_payment_process`) | 전부 0행(flag false 경로를 지난 증거) |
| Sandbox capture, 환불 객체 | 주문당 정확히 1건, 환불 2건 |
| DB 중복 4종, 종료 뒤 `PENDING`과 `FAILED` | 0 |
| 검증 | 9/9 통과 |

- [EXP-233](EXP-233-real-paypal-load-and-fault.md)의 `old-fresh`는 같은 jar의 flag 기본값(true) 경로였고, 이 run이 flag false 경로
- 관찰 범위: 새 DB에서 checkout 경로의 주문 4건과 환불 2건. 이 범위를 넘는 DB 상태 rollback 호환성 주장 0건
- 주문 단위 결제 경로(campaign)의 flag false는 아래 "후속 run" 항목에 기록한 범위만 관찰

## 포화 결과

- 측정 대상: checkout 생성(장바구니 담기, checkout 생성, FX fixture 삽입)과 결제 제출(`POST /api/checkouts/{id}/payment`, 실제 Sandbox 주문 생성 포함)을 worker별로 반복. 승인, capture, 환불은 제외
- 구매자 worker마다 계정 1개, 단계마다 로그인을 측정 구간 밖에서 끝낸 뒤 20초 동안 반복, 단계가 끝난 뒤 마지막 반복의 완료를 기다린 경과 시간으로 처리량 계산
- FX fixture는 건마다 컨테이너를 띄우지 않도록 상주 psql 연결 하나로 삽입
- 중단 규칙: 429, 5xx, 연결 오류 단위가 전체 단위의 1%를 넘으면 그 단계에서 중단
- 오류 비율 단위: checkout 생성 1회와 결제 제출 1회를 각각 1단위로 센 값, 503을 받은 worker가 `Retry-After`(1~3초)를 기다리지 않고 곧바로 다음 반복으로 넘어가므로 오류 단위 수는 실제 사용자 재시도보다 크게 나옴

### 실행 구성

| 실행 | 앱 설정 | worker 단계 | 앱 재기동 | 목적 |
|---|---|---|---|---|
| `saturation1` | 기본 | 3, 6, 12, 24 | 0회 | 기본 설정, 6에서 중단 |
| `saturation2` | `LATENCY_TARGET=PT10S`(adaptive 감소를 사실상 끔, CRITICAL limit 8 고정) | 3, 6, 12, 24 | 0회 | 정적 limit 효과, 12에서 중단 |
| `saturation3` | `DRY_RUN=true`(판정과 metric만 남기고 거절 0) | 3, 6, 12, 24 | 0회 | 거절 없는 앱 처리량 |
| `saturation4` | 기본 | 2, 3, 4, 6 | 단계마다 재기동 | adaptive limit 상태가 단계 사이에 넘어가지 않는 기본 설정 |

### 단계별 수치

`saturation1`(기본 설정, 앞 단계 상태가 넘어감). load1은 단계 안 표본의 첫 값과 최대

| worker | 성공 반복 | 반복/초 | 제출 p50/p95/최대(ms) | 제출 HTTP | 오류 단위 비율 | load1 |
|---|---|---|---|---|---|---|
| 3 | 53 | 2.38 | 1,131/1,726/1,973 | 200 53 | 0% | 6.21/9.37 |
| 6 | 66 | 2.95 | 1,186/1,475/5,816 | 200 66, 503 245 | 39.4% | 8.46/32.08(맥락용) |

`saturation2`(adaptive 끔, CRITICAL limit 8 고정)

| worker | 성공 반복 | 반복/초 | 제출 p50/p95/최대(ms) | 제출 HTTP | 오류 단위 비율 | in-flight 최대 | load1 |
|---|---|---|---|---|---|---|---|
| 3 | 51 | 2.31 | 1,111/2,146/2,975 | 200 51 | 0% | 3 | 7.78 |
| 6 | 107 | 4.82 | 1,122/1,384/1,588 | 200 107 | 0% | 6 | 6.96/10.19 |
| 12 | 142 | 6.41 | 1,152/1,558/1,975 | 200 142, 503 1,202 | 44.7% | 8 | 9.78/10.70 |

`saturation3`(`DRY_RUN=true`, 거절 0, 판정만 기록)

| worker | 성공 반복 | 반복/초 | 제출 p50/p95/최대(ms) | 제출 HTTP | 오류 단위 | CRITICAL limit 첫/최소 | would_shed | URL 없는 200 | load1 |
|---|---|---|---|---|---|---|---|---|---|
| 3 | 55 | 2.48 | 1,118/1,571/1,790 | 200 55 | 0 | 8/6 | 0 | 0 | 6.45 |
| 6 | 115 | 5.20 | 1,097/1,320/1,346 | 200 116 | 0 | 6/2 | 45 | 1 | 5.10 |
| 12 | 225 | 10.18 | 1,117/1,351/1,453 | 200 225 | 0 | 2/2 | 186 | 0 | 3.93/5.23 |
| 24 | 435 | 19.70 | 1,104/1,519/3,332 | 200 437 | 0 | 2/2 | 398 | 2 | 5.85/7.47 |

`saturation4`(기본 설정, 단계마다 앱 재기동)

| worker | 성공 반복 | 반복/초 | 제출 p50/p95/최대(ms) | 제출 HTTP | 오류 단위 비율 | CRITICAL limit 첫/최소 | in-flight 최대 | load1 |
|---|---|---|---|---|---|---|---|---|
| 2 | 32 | 1.45 | 1,114/2,303/2,360 | 200 32 | 0% | 8/7 | 2 | 7.45 |
| 3 | 53 | 2.40 | 1,110/1,810/1,843 | 200 53 | 0% | 8/6 | 3 | 5.88/9.36 |
| 4 | 68 | 3.08 | 1,129/1,797/2,404 | 200 68 | 0% | 8/5 | 4 | 8.64/8.75 |
| 6 | 88 | 3.96 | 1,186/1,870/2,239 | 200 88, 503 50 | 18.1% | 8/4 | 6 | 18.79/23.67(맥락용) |

- checkout 생성 p50은 모든 단계에서 28~112 ms, p95는 54~277 ms(제출 p50 1.1초 대비 짧음), checkout 생성 HTTP 오류 0
- 앱 쪽 자원: Hikari active 최대 1~6, pending 최대 0(전 단계), JVM CPU 평균 2~14%(2초 표본, `process.cpu.usage`, 일부 표본이 100%를 넘고 한 단계는 음수 표본이 섞여 평균 산출 불가). CPU와 DB 연결 풀이 포화한 단계 0
- 503 본문은 `LOAD_SHED`: [ADR-0157](../02-decisions/adr/ADR-0157-load-shedding.md)의 priority별 동시 처리 상한이 낸 거절. 결제 제출(`POST /api/checkouts/*/payment`)은 CRITICAL, 기본 상한 8, latency target 0.5초를 넘으면 상한을 줄이고(최소 상한의 4분의 1, 즉 2) 70% 아래에서 늘림
- 해석에 쓴 근거: ① `saturation2`는 상한 8이 유지되는 동안 in-flight 최대 8에서 거절 1,202건, 성공 처리량 6.41/초가 상한 8과 제출 지연 약 1.15초의 비(약 7/초)와 같은 규모 ② `saturation3`은 거절 없이 같은 지연에서 24 worker까지 처리량이 단계마다 95~109% 늘어 19.70/초, adaptive limit이 8에서 2까지 내려간 것을 `would_shed`가 보여줌 ③ `saturation4`는 앱을 단계마다 재기동해도 limit 최소값이 7, 6, 5로 단계 worker 수가 늘수록 낮아졌고 worker 6에서 거절 시작
- 가설 H4는 기각: 24 worker(약 20회/초 주문 생성)까지 Sandbox는 429나 5xx를 내지 않았고 제출 p95는 1.3~1.5초로 유지. 거절 없이 돌린 구성에서 처리량은 Sandbox 한도가 아니라 worker 수에 따라 올랐고, 기본 설정에서 처음 보인 한계는 앱의 adaptive load shedding(latency target 0.5초가 Sandbox 호출 지연 약 1.1초보다 낮아 CRITICAL limit이 내려감)
- knee(기본 설정): 처리량 증가율 25% 미만 규칙으로는 산출 0건, 오류 시작 지점으로 대체해 worker 4(오류 0)에서 6(오류 시작) 사이. 이 지점은 `saturation1`의 6에서도 거절이 나타나 방향이 같으나 두 6-worker 단계 모두 호스트 오염 구간이라 비율 값은 맥락용
- 결제 제출에 실제 Sandbox 호출이 들어 있으므로 위 처리량 값은 앱 단독 용량이 아님. 앱 소유 구간 단독 용량 주장 0건
- 승인 URL 없는 200(결제 제출 응답에 `paymentApprovalUrl` 없음)이 `saturation3`에서 3건(worker 6에서 1건, 24에서 2건): 응답 형태와 원인 미기록(하네스에 상세 기록 항목이 없었음). 앱 상태를 `PAID`로 만들지 않는 응답이라 중복 위험은 보지 못했으나 원인 확정 0건

## GUI

- Grafana 12.1.1 + 공식 image renderer, 대시보드 [`paypal-real-load.json`](../../load-tests/paypal-real-load/grafana/dashboards/paypal-real-load.json) 그대로(표 데이터는 postgres-exporter가 DB를 직접 센 값이라 앱과 별개)
- 캡처 파일(작업 폴더의 exp234 결과 폴더, 저장소에 올리지 않음)
  - Kafka: `kafka2-done.png`, `kafka2-pending.png`, `kafka2-final-state.png`, `kafka2-app-gauges.png`, `kafka2-hikari-up.png`, `kafka2-http-max.png`, `kafka2-failed.png`
  - 주문 단위 결제: `orderpay1-done.png`, `orderpay1-pending.png`, `orderpay1-final-state.png`
- 읽는 법: `kafka2-done.png`는 `refund_payment_outbox` `DONE` 선이 6에서 약 14초 멈췄다가 10까지 오르는 모양이 broker pause 구간, `kafka2-final-state.png`는 `checkout_payment_process` 20행, 환불 준비, 환불 process, 환불 outbox, 결과 event outbox 각 10행이 전부 `DONE`. `orderpay1-done.png`는 `order_payment_process` `DONE`이 3에서 6으로 두 단계 오르고 환불 준비와 process가 2까지 오르는 모양
- flamegraph와 JFR: 이번 실험은 실행 0건

## 해석

- 질문 1: 환불 10건 Kafka 경로 2회에서 Sandbox 환불 객체 수가 요청 수와 같고 두 outbox가 전부 `DONE`, DLQ 0, lag 0, 대사 finding 0. broker pause 15초 중 환불(provider 호출이 진행 중인 시점)도 재시도 없이 수렴하고 중복 환불 0; H1은 관찰한 범위에서 성립
- payment topic의 중복 발행 1건은 at-least-once 계약의 정상 모양이고 inbox가 흡수. 중복이 생기는 조건은 pause 중 전송 실패와 재전송으로 추정하나 확정 0건
- 질문 2: campaign 주문 6건과 환불 2건에서 `order_payment_process` 6행이 `DONE`, 중복 0. H2는 성립(1회 관찰)
- 질문 3: flag false 경로가 새 DB에서 주문 4건과 환불 2건을 통과. H3는 관찰한 범위에서 성립
- 질문 4: 기본 설정에서는 worker 4까지 오류 0, 6에서 `LOAD_SHED` 503; 거절을 끈 구성에서는 24 worker까지 오류 0. H4 기각
- 운영 영향: 결제 제출이 CRITICAL이면서 provider 호출 지연(약 1.1초)이 adaptive latency target(0.5초)보다 길어, 동시 결제 제출이 4~6건을 넘기면 기본 설정이 스스로 거절. 이번 실험은 설정 변경 0건이고 provider 호출 route의 latency target 분리는 후속 검토 후보

## 한계

- 단일 호스트, 단일 앱 인스턴스, 모놀리스 재고, 시나리오별 run 1~4회, 통계적 유의성 주장 0건
- 호스트 오염: 같은 시각 다른 프로젝트의 CPU 부하 프로세스와 다른 에이전트의 측정 병행
  - 시간 값의 clean window 기준(시작 8 미만, 최대 12 이하): `kafka1`(6.93, 9.22), `kafka2`(4.51, 9.92), `orderpay1`(7.97, 8.54), `flagoff1`(6.93, 7.39), `saturation2`, `saturation3`, `saturation4`의 worker 2~4 단계
  - 맥락용: `saturation1`의 worker 6(load1 최대 32.08), `saturation4`의 worker 6(최대 23.67). 중복과 수렴 같은 불변식은 그대로 근거
  - 측정 잠금: 내 잠금이 `kafka2` 시작 약 30분 뒤 만료로 회수되어 `saturation1` 후반이 다른 에이전트의 잠금 구간과 겹친 가능성 존재. 이후 run은 heartbeat로 잠금 유지
- Kafka: 단일 broker, replication 1, 장애는 pause 15초 1종, 한 시점(provider 호출 claim 직후) 1곳. broker kill, 네트워크 단절, consumer 중지, relay 중 앱 kill 등 다른 형태는 실행 0건
- 대사 finding 0은 stale 기준 5분을 그대로 둔 값이라 15초 pause 안에서는 `REFUND_RESULT_EVENT_NOT_DELIVERED`가 발생할 수 없는 조건; 이 항목은 주문 불일치 쪽(`REFUND_RESULT_OUTBOX_ORDER_MISMATCH`)과 scanner 동작 확인(실행 26회, `kafka2`)에 가까운 항목. 같은 기준의 직접 SQL 대조(DONE 결과 event와 주문 환불 상태, 금액)도 불일치 0건
- 환불 outbox `attempts`가 실패 시 감소하는 구현이라 재시도 횟수를 이 열로 집계 불가. 재전송 여부는 topic 덤프(`kafka2`만)로 확인
- 주문 단위 결제: campaign 주문 6건 1회, 같은 판매자 SKU 하나, 구매자 3명, 주문 취소와 만료 경로 실행 0건. ticket 상태 관찰은 하네스 결함으로 일부 누락(위 참고)
- flag false: 새 DB와 checkout 경로만, 재배포 도중 kill, `b2525611` 이전 release로의 되돌림, 단일 transaction 경로의 장애 주입은 실행 0건
- 포화: 단계당 20초 1회, Sandbox 주문 생성이 포함된 값이라 앱 단독 용량 아님, 승인과 capture 단계 제외, 재시도 정책 없는 worker라 오류 단위 수가 부풀려짐, CPU는 2초 표본의 평균, URL 없는 200 3건 원인 미상, 기본 설정의 6-worker 비율은 오염 구간 값
- 포화 run의 검증 항목 실패 3건: `saturation1` S6, `saturation2` S12, `saturation4` S6의 "오류 비율 1% 이하" 항목, 이 항목은 중단 조건을 확인하는 판정이라 실패 자체가 결과이고 코드 결함이 아님. `saturation3`의 S6, S24 항목은 URL 없는 200 때문에 실패
- 하네스 결함과 재실행 이력
  - `saturation1`은 load shedding limit과 앱 CPU를 기록하지 않아 `saturation2` 이후 run에 추가
  - 포화 소형 run(`smoke-sat1`, worker 2와 4, 8초)에서 앱 CPU와 Hikari가 비어 있어 actuator의 `/actuator/metrics`가 아니라 `/actuator/prometheus` 본문을 읽도록 수정(앱이 prometheus 경로만 노출)
  - `orderpay1`은 시작 전 호스트 load1이 8 미만으로 내려오기를 약 14분 기다림
- 앱 로그 경고: `PayPalReconciliationScheduler`의 `UNMATCHED` 거래 경고가 반복(Sandbox 계정의 다른 거래), 이 실험의 대상 아님

## 후속 run

- 이 절은 위 run 이후 추가로 돌린 항목의 결과만 기록, 결과가 없는 항목은 실행 0건으로 남김
- 구매자별 token으로 ticket 상태를 조회하는 `orderpay` 재실행, 이전 release jar의 campaign 주문 flag false(`FLAG_OFF=1 PHASES=orderpay`) 실행, `SAT_FRESH_APP=1` 기본 설정 worker 4, 5, 6 재실행, 거절 없는 구성의 URL 없는 200 상세 기록: 결과 아래 기록 전까지 실행 0건

## 재현

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@25 DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_RYUK_DISABLED=true
# Kafka 환불 경로와 broker pause 15초
REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 KAFKA=1 PHASES=kafka KAFKA_ORDERS=20 KAFKA_REFUNDS=10 KAFKA_PAUSE_SECONDS=15 CONCURRENCY=3 bash load-tests/paypal-real-load/run-local.sh
# 주문 단위 결제 경로(campaign ticket)
REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 PHASES=orderpay ORDERPAY_ORDERS=6 ORDERPAY_REFUNDS=2 CONCURRENCY=3 bash load-tests/paypal-real-load/run-local.sh
# 이전 release jar, 세 payment-process flag false
REAL_SANDBOX_OPT_IN=YES ATLAS_APP_JAR=<b2525611 jar> FLAG_OFF=1 \
  APP_EXTRA_ENV_ADD="ATLAS_CHECKOUT_PAYMENT_PROCESS_ENABLED=false ATLAS_ORDER_PAYMENT_PROCESS_ENABLED=false ATLAS_REFUND_PAYMENT_PROCESS_ENABLED=false" \
  PHASES=load N_ORDERS=4 CONCURRENCY=2 REFUND_EVERY=2 bash load-tests/paypal-real-load/run-local.sh
# 포화: 기본 설정, adaptive 감소 끔, 거절 끔, 단계마다 앱 재기동
REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 PHASES=saturation SAT_WORKERS=3,6,12,24 SAT_DURATION_S=20 bash load-tests/paypal-real-load/run-local.sh
REAL_SANDBOX_OPT_IN=YES PHASES=saturation APP_EXTRA_ENV_ADD="ATLAS_LOAD_SHEDDING_LATENCY_TARGET=PT10S" bash load-tests/paypal-real-load/run-local.sh
REAL_SANDBOX_OPT_IN=YES PHASES=saturation APP_EXTRA_ENV_ADD="ATLAS_LOAD_SHEDDING_DRY_RUN=true" bash load-tests/paypal-real-load/run-local.sh
REAL_SANDBOX_OPT_IN=YES PHASES=saturation SAT_WORKERS=2,3,4,6 SAT_FRESH_APP=1 bash load-tests/paypal-real-load/run-local.sh
```

- 필요: git 제외 `.env.local`의 Sandbox 자격 증명과 구매자 계정, Docker(Colima), JDK 25, node, 호스트 전체 측정 잠금
- 결과 위치: `RESULTS_DIR`(기본은 작업 폴더의 결과 폴더), 원자료(`summary.json`, 주문별 JSON, backlog 표본, topic 덤프 요약, Grafana PNG)의 저장소 업로드 0건
- 이 문서의 표가 숫자의 정본, 원자료 삭제 시 `load-flow.mjs`와 위 명령으로 재생성

## 결론

- Kafka 환불 경로는 실제 Sandbox 환불 10건과 broker pause 15초에서 중복 없이 수렴하고 두 outbox와 대사 지표가 정리(payment topic 중복 발행 1건은 inbox가 흡수)
- 주문 단위 결제 경로(`order_payment_process`)는 campaign 주문 6건과 환불 2건에서 `DONE` 수렴
- 이전 release의 세 flag false 단일 transaction 경로는 새 DB에서 주문 4건과 환불 2건을 통과
- 기본 설정의 결제 제출 한계는 Sandbox가 아니라 adaptive load shedding에서 먼저 나타나고 worker 4~6 사이에서 시작. 거절을 끈 구성에서는 24 worker까지 Sandbox 한도 신호 0건
- 성능 개선 주장 0건, 앱 단독 최대 처리량 주장 0건

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| Kafka 환불 경로 10건에서 Sandbox 환불 중복 0, 두 outbox 10행 `DONE`, DLQ 0, lag 0 | `kafka1`, `kafka2` 각 검증 14건, Sandbox 직접 조회 | 측정 2회(clean window) |
| broker pause 15초 중 환불 5건이 재시도 없이 수렴하고 중복 환불 0 | `kafka1`, `kafka2` 장애 wave | 측정 2회(provider 호출 claim 직후 1곳) |
| payment topic 중복 발행 1건을 consumer inbox가 흡수 | `kafka2` topic 덤프와 duplicate metric 1, `kafka1` offset 합 11 | 관찰 2회(원인은 가설) |
| shadow 대사 finding 0 | `reconciliation_finding` 0행, scanner 26회, 직접 SQL 불일치 0 | 측정 2회(stale 5분 조건, NOT_DELIVERED는 이 조건에서 발생 불가) |
| campaign 주문에서 capture 중복 0, `order_payment_process` `DONE` 수렴, 주문 기준 환불 수렴 | `orderpay1` 검증 9건 | 측정 1회 |
| 이전 jar flag false 경로가 새 DB에서 주문 4건과 환불 2건 수렴 | `flagoff1` 검증 9건, 세 process 표 0행 | 측정 1회 |
| 기본 설정에서 결제 제출 거절은 worker 4~6 사이에서 시작 | `saturation4`(4에서 0, 6에서 18.1%), `saturation1`(6에서 39.4%) | 측정 각 1회, 6-worker 단계는 호스트 오염 |
| 거절은 adaptive limit(latency target 0.5초) 때문이고 Sandbox 한도가 아님 | `saturation2`, `saturation3`, `saturation4`의 limit, in-flight, would_shed 지표 | 측정 각 1회(원인은 지표 정합, 설정 변경 실험 0건은 아님) |
| 거절 없는 구성에서 24 worker까지 429와 5xx 0 | `saturation3` | 측정 1회(20초 구간) |
| 성능 개선, 앱 단독 용량, 지연 개선 | 미해당 | 주장 0건 |

## 검증 상태

- 실행한 시험: Kafka `kafka1`, `kafka2` 각 14/14, 주문 단위 결제 `orderpay1` 9/9, flag false `flagoff1` 9/9, 포화 `saturation1`~`saturation4`(오류 비율 판정 실패 3건과 URL 없는 200 판정 실패 2건 포함), 전부 실제 Sandbox
- 시간 값의 신뢰: `kafka1`, `kafka2`, `orderpay1`, `flagoff1`, `saturation2`~`saturation4`의 worker 2~4 단계는 clean window, 나머지는 맥락용
- 범위 밖: broker pause 외 Kafka 장애, campaign 주문 취소와 만료, flag false의 재배포 도중 장애, JFR과 flamegraph는 실행 0건
- 원자료: 작업 폴더에만 보관(`summary.json`, 주문별 JSON, backlog 표본, Grafana PNG), 이 문서의 표가 정본
- 문서 검사: `python3 .omp/scripts/doc-style.py --base origin/main --head HEAD`
