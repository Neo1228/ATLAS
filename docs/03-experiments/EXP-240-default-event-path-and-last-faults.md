# EXP-240: 기본 event 경로와 마지막 장애 검증

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU 2 worker, S/P `S0/P0`
- 상태: 측정 완료, 실제 PayPal Sandbox, 단일 호스트, 시나리오별 run 1회, 검증 항목 전부 통과(호스트 load1 오염 구간 포함, 한계 절 참고)
- 날짜: 2026-12-18
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [#1363](https://github.com/Neo1228/ATLAS/issues/1363), [#1364](https://github.com/Neo1228/ATLAS/issues/1364), [EXP-233](EXP-233-real-paypal-load-and-fault.md), [EXP-234](EXP-234-kafka-order-path-saturation.md), [EXP-235](EXP-235-readmodel-separation-and-network-partition.md), [EXP-237](EXP-237-db-partition-sigterm-kafka.md), [EXP-239](EXP-239-redeploy-kill-and-readmodel-rollback.md), [ADR-0219](../02-decisions/adr/ADR-0219-cross-module-transaction-split.md), [runbook](../02-decisions/eda-cutover-runbook.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능 검증과 소규모 부하) |
| rate | 미해당 (Sandbox rate limit 보호를 위해 worker 2개가 순차 처리, 요청 속도 지정 0건) |
| VU/thread | 기본 경로 2 worker, Kafka broker 장애 2 worker, 주문 단위 결제 2 worker(추가 계정 2명) |
| duration | 기본 경로 run 약 1분 30초, Kafka 장애 run 약 3분(broker stop 20초 1회), 주문 단위 결제 run 약 1분 |
| dataset | 기본 경로 주문 4건과 환불 2건; Kafka 장애 주문 6건과 환불 4건(대조 2, 장애 2); 주문 단위 결제 주문 2건, 환불 1건, 취소 1건, 만료 1건; V41 rollback 시드 원장 항목 2건과 투영 1행, SKU 1개, 단가 1,000원, 수량 1 |
| 공식 | 공식 미적용 (용량 산출 0건) |
| 판정 | 검증 항목 통과 여부(중복 0, 수렴, 정체 행 0, DLQ 0, 이벤트 유실 0, 예약 해제, V41 스크립트 결과와 재기동 오류) |
| 한계 | 단일 호스트, 시나리오별 run 1회, 구매자 승인은 headless Chromium, 모든 run 이 호스트 load1 오염 구간 포함 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- runbook 장애 matrix의 마지막 미관찰 항목: broker 2개 정지와 controller 정지, campaign 주문 취소와 만료, 정산 V41 rollback SQL
- 질문 1: 환불 outbox와 결과 event consumer flag 기본값을 true로 바꾼 jar를 flag 환경 변수 없이 띄워도 실제 Sandbox 주문과 환불이 outbox와 event consumer를 지나 수렴하고 중복 0인가
- 질문 2: Kafka 3 broker에서 broker 2개를 20초 정지하거나 활성 controller broker를 20초 정지해도 환불 command outbox와 결과 event outbox가 수동 조치 없이 소진되고 이벤트 유실과 중복 0인가
- 질문 3: campaign ticket 주문을 결제 전에 취소하거나 checkout 만료로 닫으면 주문, ticket, 예약, process가 어떤 최종 상태로 수렴하고 Sandbox capture와 환불 0인가
- 질문 4: V41 rollback SQL을 outbox와 투영이 있는 DB에서 실행하면 무엇을 지우고 무엇을 남기며, 같은 jar 재기동은 어떻게 되는가

## 가설

- H1: 환경 변수 flag 지정 0건으로 실행한 기본 경로에서 주문 4건과 환불 2건이 Kafka outbox 경로로 수렴하고 두 outbox와 `event_inbox`가 전부 `DONE`, Sandbox와 DB 중복 0
- H2: broker 2개 또는 활성 controller broker를 20초 정지하면 그동안 relay 실패가 나타날 수 있지만 재기동 뒤 수동 조치 없이 outbox가 `DONE`이고 DLQ 0, lag 0, 발행 event-id 유실 0. 토픽 record 중복은 inbox가 흡수해 Business 중복 0
- H3: 결제 전 campaign 주문의 취소와 만료는 주문 terminal, ticket 종료, 예약 `RELEASED`, `payment_attempt` `NOT_STARTED`로 수렴하고 capture와 환불, capture 분개, 정체·`FAILED` process 0
- H4: V41 rollback SQL은 오류 없이 트리거, 함수 2개, 표 2개를 지우고 `flyway_schema_history` version 41 행을 삭제하며 원장과 별도 투영 DB 데이터는 유지. 같은 jar 재기동은 Flyway 검증 오류로 실패
- 반증 조건: 검증 항목 1건 이상 실패 또는 롤백 스크립트 예외 시 해당 가설 기각

## 조건

- 공통: [EXP-233](EXP-233-real-paypal-load-and-fault.md)과 같은 단일 호스트 ATLAS 1개(JDK 25), 앱 PostgreSQL 18.6, Mailpit, 실제 Sandbox 직접 연결, 구매자 승인은 headless Chromium, FX는 `SYNTHETIC_FIXTURE` 1,400 KRW/USD
- 현재 jar: 작업 트리(HEAD `c7f5e3b6`와 기본값 변경 포함)의 `bootJar -x test`, sha256 `48893cbcf31f4a3e9e201b0ac406718bc576ebaa162870ae2686354c1b815a58`
- 기본값 변경 대상: `atlas.refund.result-event.async-delivery`, `atlas.refund.outbox.enabled`, `atlas.refund.outbox.relay.enabled`, `atlas.refund.outbox.consumer.enabled`, `atlas.payment.outbox.enabled`, `atlas.payment.outbox.relay.enabled`, `atlas.payment.outbox.consumer.enabled` 기본 true, bootstrap server 기본 `localhost:9092`
- 기본 경로 실행에서 위 flag 환경 변수 입력 0건. 하네스 `run-local.sh`의 기존 `KAFKA=1` 경로는 위 7개 flag와 bootstrap, shadow 대사 scanner 환경 변수를 명시적으로 true로 넣으므로 그 경로 사용 0건
- 하네스 변경: [`run-local.sh`](../../load-tests/paypal-real-load/run-local.sh)에 `KAFKA_DEFAULT_FLAGS=1`(broker와 topic만 준비, `KAFKA_PORT=9092`로 앱 기본 bootstrap과 일치), `KAFKA_STOP_COUNT`, `KAFKA_STOP_CONTROLLER`, 활성 KRaft controller 조회(`kafka-metadata-quorum.sh describe --status`)를 추가. [`load-flow.mjs`](../../load-tests/paypal-real-load/load-flow.mjs)에 `KAFKA_STOP_CONTAINERS`, `KAFKA_ADMIN_CONTAINER`, `KAFKA_ACTIVE_CONTROLLER_NODE`, `phaseLoad`의 outbox와 `event_inbox` 관찰 및 `L5`, `orderpay`의 `ORDERPAY_CANCEL_ORDERS`와 `ORDERPAY_EXPIRE_ORDERS` 및 `P5`, `P6` 추가
- Kafka 3 broker: Apache Kafka 3.9.1 KRaft 3개(`kafka1`~`kafka3`), topic 4개 partition 3, 복제 계수 3, `min.insync.replicas=2`, `KAFKA_STOP_COUNT=2`는 `kafka2`와 `kafka3` 정지, `KAFKA_STOP_CONTROLLER=1`은 실행 전 조회한 활성 controller broker 정지, 각 20초 유지 뒤 `docker start`, under-replicated partition 0까지 최대 60초 대기
- 장애 트리거: 환불 장애 wave 2건 요청 뒤 provider 호출 claim(`payment_refund_operation.provider_call_claim_until`)이 DB에 잡힌 순간 broker 정지
- V41 rollback: 현재 jar 첫 기동으로 앱 DB Flyway V1~V87 적용, `settlement_entry_event_capture` 트리거를 켜고 balanced 원장 분개 1건(항목 2건), `settlement_entry_event_cursor` 1행, 별도 PostgreSQL의 투영 4개 표와 `settlement_projection_entry`, `settlement_projection_seller` 각 1행 준비 뒤 `scripts/db/rollback/V41__undo_settlement_entry_event_outbox.sql`을 `psql -v ON_ERROR_STOP=1 -1`로 실행. 이어 같은 jar를 재기동해 Flyway 결과 관찰

## 결과: 기본값 event 경로

실행 `default-path`(`rload-mxsvqjhv`), `PHASES=load N_ORDERS=4 CONCURRENCY=2 REFUND_EVERY=2 KAFKA=1 KAFKA_DEFAULT_FLAGS=1 KAFKA_PORT=9092`, 앱 추가 env는 `ATLAS_AUTH_THROTTLE_ORIGIN_LIMIT=100000`뿐이고 outbox, async, scanner flag 줄은 `<없음>`으로 출력됨. 검증 9/9 통과

| 항목 | 값 |
|---|---|
| 주문 4건 | 전부 `PAID`와 `checkout_payment_process` `DONE`, 오류 0, 승인 재시도 0, 30.5초 |
| 환불 2건 | HTTP 200 2건, API p50 96 ms, 요청부터 수렴까지 p50 3.59초(최대 5.85초), 최종 `COMPLETED/DONE/COMPLETED/DONE` |
| `refund_payment_outbox` | 2행 `DONE`, `attempts` 최대 1, 2 이상 행 0 |
| `payment_refund_result_outbox` | 2행 `DONE`, `attempts` 최대 1, 2 이상 행 0 |
| `event_inbox` | `refund-payment-event` 2행 `DONE`, `payment-refund-result` 2행 `DONE`, `attempts` 최대 1 |
| Sandbox capture와 환불 | capture 주문 4건 전부 정확히 1건, 환불 2건(주문당 1건), 주문당 2건 이상 0 |
| DB 중복 4종 | 전부 0 |
| 종료 뒤 `PENDING` 행, `FAILED` process 행 | 전부 0, 0 |
| backlog 표본 최대 | `checkout_payment_process` 1, `refund_payment_process` 1, `refund_payment_outbox` 2, `payment_refund_result_outbox` 1 |
| 마지막 응답 뒤 backlog 0 표본까지 | 6.07초 |
| 측정 시작 load1, run 중 최대 | 20.77, 20.77(시작 8 초과, 시간 값 맥락용) |

- 앱 추가 env에 outbox, async, bootstrap override가 없음에도 환불이 `COMPLETED`로 반영되고 두 outbox와 `event_inbox`가 `DONE`으로 차며, 기본값이 동기 reconcile이 아니라 Kafka 결과 event consumer 경로임을 관측
- 앱 로그 WARN 24줄은 PayPal reconciliation의 `EXACT_PROVIDER_ID_MAPPING_NOT_FOUND`이고 Kafka 연결 오류 줄 0건
- 같은 기본값 구성의 `orderpay-control` run에서도 환경 변수 flag 지정 0건으로 campaign 주문 2건과 환불 1건이 두 outbox `DONE`으로 수렴(아래 결과 표)

## 결과: Kafka broker 2개 정지와 controller 정지

### broker 2개 정지(`kafka-stop2b`)

실행 `kafka-stop2b`(`rload-mxswfbkp`), `KAFKA_STOP_COUNT=2`로 `kafka2`와 `kafka3` 정지, 장애 전 조회한 활성 controller node는 2(`kafka2`)라 정지 집합이 controller와 controller quorum voter 1개를 포함했고 정지 중 controller quorum 구성원은 1/3만 살아 있었다(하네스 event의 `controllerStopped=false`는 `KAFKA_STOP_CONTROLLER` flag 미지정 표시). 검증 15/15 통과

| 항목 | 값 |
|---|---|
| 정지 trigger | claim 확인 681 ms, claim 1건 |
| 정지 시점 상태 | 환불 command outbox `PUBLISHED` 2행, `PENDING` 0, `DONE` 0, 결과 event outbox 0행, 완료된 환불 0건 |
| 정지 시간, 정지 집합 | 20,815 ms, 정지 count 2(`kafka2`, `kafka3`), 활성 controller node 2 포함 |
| start 뒤 under-replicated 0까지 | 4,592 ms |
| 환불 장애 wave 2건 API | HTTP 200 2건, p50 219.7 ms |
| 요청부터 두 outbox `DONE`까지 | p50 30,145.6 ms, 최대 41,307.5 ms |
| start 명령 뒤 수렴 | 8.56초, 19.69초 |
| 장애 wave 재시도 | 0건(재시도 없이 수렴 2건) |
| 주문 6건, 대조 wave 환불 2건 | 전부 `PAID`, 대조 수렴 p50 3.82초(최대 6.50초) |
| 두 outbox | 환불 command 4행 `DONE`, 결과 event 4행 `DONE`, `attempts` 최대 1, 2 이상 행 0 |
| 환불 command topic | record 4, distinct event-id 4, 같은 event-id 중복 0 |
| 결과 event topic | record 6, distinct event-id 4, 같은 event-id 중복 1(event-id 하나가 partition 1 offset 1과 2와 3에 record 3개), DLQ 0, consumer group lag 0 |
| `event_inbox` | 소비자별 4행 `DONE`, `attempts` 최대 1, payment consumer duplicate outcome metric 2 |
| shadow 대사 finding, 직접 SQL 불일치 | 0, 0(scanner 실행 24회) |
| Sandbox와 DB 중복 | capture 주문 6건 정확히 1건, 환불 4건(주문당 1건), DB 중복 4종 0 |
| 종료 뒤 `PENDING`·`FAILED` | 0, 0 |
| backlog 표본 최대 | `refund_payment_outbox` 2, `payment_refund_result_outbox` 1, 나머지 0 |
| 앱 로그 Kafka 관련 WARN·ERROR 줄 | 76(relay 실패 WARN 1, producer `produce response` 재시도 8, 연결 경고 포함) |
| 측정 시작 load1, run 중 최대 | 24.51, 30.44(시간 값 맥락용) |

- broker 2개 정지로 controller quorum과 `min.insync.replicas=2` 조건이 무너진 동안 결과 event relay가 `IllegalStateException` 실패 1줄과 producer 재시도 8줄을 남기고 재기동 뒤 자동으로 소진, outbox 4행 `DONE`, DLQ 0, lag 0
- 결과 event topic에서 같은 event-id가 record 3개로 발행되어 토픽 record 중복 2건이 발생, payment consumer inbox duplicate outcome metric 2가 이를 흡수해 `event_inbox` `DONE` 4행, Sandbox 환불 4건, capture와 환불 중복 0 유지, 발행 event-id 기준 유실 0(4/4)
- 이 중복은 [EXP-234](EXP-234-kafka-order-path-saturation.md)의 단일 broker pause run에서 관찰된 payment topic at-least-once 중복과 같은 계열이고, 이번에는 controller quorum 상실과 broker 재기동 구간에서 1개 event-id에 중복 2건이 나타남. 중복 record를 만든 경로(relay 실패, producer 재시도) 분리 0건

### 활성 controller 정지(`kafka-controller2`)

실행 `kafka-controller2`(`rload-mxswag1o`), 장애 전에 `kafka-metadata-quorum.sh describe --status`로 조회한 활성 controller node는 2, 정지 대상은 그 broker 1개. 검증 15/15 통과

| 항목 | 값 |
|---|---|
| 정지 trigger | claim 확인 669 ms, claim 1건 |
| 정지 시점 상태 | 환불 command outbox `PUBLISHED` 2행, `PENDING` 0, `DONE` 0, 결과 event outbox 0행, 완료된 환불 0건 |
| 정지 시간, 정지 대상 | 20,625 ms, 정지 count 1, `controllerStopped=true`, 활성 controller node 2 |
| start 뒤 under-replicated 0까지 | 7,372 ms |
| 환불 장애 wave 2건 API | HTTP 200 2건, p50 1,020.7 ms |
| 요청부터 두 outbox `DONE`까지 | p50 29,537.8 ms, 최대 29,538.3 ms |
| start 명령 뒤 수렴 | 7.74~7.96초 |
| 장애 wave 재시도 | 0건(재시도 없이 수렴 2건) |
| 주문 6건, 대조 wave 환불 2건 | 전부 `PAID`, 대조 수렴 p50 3.61초(최대 6.10초) |
| 두 outbox | 환불 command 4행 `DONE`, 결과 event 4행 `DONE`, `attempts` 최대 1, 2 이상 행 0 |
| topic record와 event-id | 환불 4/4, 결과 4/4, 같은 event-id 중복 0, DLQ 0, consumer group lag 0 |
| `event_inbox` | 소비자별 4행 `DONE`, `attempts` 최대 1 |
| shadow 대사 finding, 직접 SQL 불일치 | 0, 0(scanner 실행 24회) |
| DB 중복 4종, 종료 뒤 `PENDING`·`FAILED` | 전부 0 |
| backlog 표본 최대 | `checkout_payment_process` 1, `refund_payment_preparation` 2, `refund_payment_outbox` 2, `payment_refund_result_outbox` 1 |
| 앱 로그 Kafka 관련 WARN·ERROR 줄 | 21(relay 실패 WARN 1, producer 재시도와 연결 경고 포함) |
| 측정 시작 load1, run 중 최대 | 26.00, 27.25(시간 값 맥락용) |

- 활성 controller를 20초 정지한 동안 정지 시점 outbox `PUBLISHED` 2행의 provider 실행은 진행됐고 결과 event outbox relay가 `IllegalStateException` 실패 1줄을 남긴 뒤 start와 ISR 복구 뒤 자동 재시도로 소진
- 앱이 HTTP 200으로 받은 환불 2건은 클라이언트 재시도 0건으로 수렴, 발행과 소비 event-id가 환불 4건과 결과 4건으로 같고 토픽 record 중복 0(DLQ 0, lag 0)
- 활성 controller 조회를 추가하기 전 `kafka1`을 정지한 예비 run도 15/15 통과했지만 활성 controller 노드 기록 0건이라 정본에서 제외, 조회를 추가한 `kafka-controller2`를 정본으로 사용

## 결과: campaign 주문 취소와 만료

실행 `orderpay-control`(`rload-mxsw89jf`), `PHASES=orderpay ORDERPAY_ORDERS=2 ORDERPAY_REFUNDS=1 ORDERPAY_CANCEL_ORDERS=1 ORDERPAY_EXPIRE_ORDERS=1 CONCURRENCY=2 KAFKA=1 KAFKA_DEFAULT_FLAGS=1 KAFKA_PORT=9092`, 환경 변수 flag 지정 0건. 검증 11/11 통과

| 항목 | 값 |
|---|---|
| campaign 주문 2건 | 전부 `PAID`, `order_payment_process` 2행 `DONE`(outcome `PAID`, `attempts` 1, 단계 31/31), `checkout_payment_process` 0행, ticket `CHECKOUT_SUBMITTED` |
| capture 응답 뒤 process `DONE` | p50 89 ms(최대 100 ms) |
| 환불 1건 | HTTP 200, `COMPLETED/DONE/COMPLETED/DONE`, API 185 ms, 요청부터 수렴 2.92초 |
| Sandbox 확인 | capture 주문 2건 전부 정확히 1건, 환불 1건, DB 중복 4종 0, 정체와 `FAILED` 행 0 |
| 측정 시작 load1, run 중 최대 | 33.07, 33.07(시간 값 맥락용) |

### 취소와 만료 주문의 상태

| 항목 | 취소(API `POST /api/orders/{id}/cancel`) | 만료(만료 시각 이동 뒤 1초 sweep) |
|---|---|---|
| 요청 응답 | HTTP 200, 같은 key 재호출 HTTP 200 `CANCELLED` | DB의 `checkout_expires_at`을 과거로 이동 |
| 직전 상태 | 주문 `RESERVED`, ticket `CHECKOUT_STARTED`, 예약 `RESERVED`, attempt `NOT_STARTED`, process 행 0 | 동일 |
| 최종 주문 상태 | `CANCELLED` | `EXPIRED` |
| 최종 ticket 상태 | `CHECKOUT_FAILED` | `EXPIRED` |
| 최종 예약 상태 | `RELEASED` | `RELEASED` |
| 최종 attempt 상태 | `NOT_STARTED` | `NOT_STARTED` |
| `order_payment_process` 행 수 | 0 | 0 |
| capture, 환불, capture 분개 | 0, 0, 0 | 0, 0, 0 |
| Sandbox 주문 생성 | 0건(`provider_order_id` 없음) | 0건 |
| 종료 뒤 `PENDING`, `FAILED` process 행 | 0, 0 | 0, 0 |

- 결제 제출 전 `RESERVED` campaign 주문의 취소와 만료는 `order_payment_process` 행을 만들지 않고 주문 상태, ticket 상태, 재고 예약 해제로 끝남. process 최종 상태 관찰 대상은 이 두 경로에 행 0건
- 만료는 기본 `checkout-window` `PT10M`을 기다리지 않고 시험 대상 주문의 `checkout_expires_at`만 과거로 옮겨 1초 주기 만료 sweep이 처리하도록 설정. 애플리케이션의 자연 10분 만료 대기 실행 0건
- 취소와 만료 모두 Sandbox 주문 생성 전에 끝나 capture와 환불, capture 분개, `payment_attempt`의 provider 식별자 0건

## 결과: V41 rollback SQL

현재 jar 첫 기동으로 앱 DB migration을 V87까지 적용하고 outbox 트리거를 켠 상태에서 원장 분개 1건(항목 2건)을 넣어 `settlement_entry_event` 2행과 cursor 1행을 만들고, 별도 투영 DB에 모듈 migration SQL로 만든 표 4개와 `settlement_projection_entry`, `settlement_projection_seller` 각 1행을 준비. `psql -v ON_ERROR_STOP=1 -1 -f scripts/db/rollback/V41__undo_settlement_entry_event_outbox.sql` 실행 결과는 종료 코드 0

| 항목 | 실행 전 | 실행 후 |
|---|---|---|
| `flyway_schema_history` version 41 행 | 1 | 0(최대 version 87 유지) |
| `settlement_entry` 트리거 `settlement_entry_event_capture` | 1 | 0 |
| `settlement_entry_event` 표 | 존재 | 삭제 |
| `settlement_entry_event_cursor` 표 | 존재 | 삭제 |
| 함수 `record_settlement_entry_event`, `reject_settlement_entry_event_mutation` | 1, 1 | 0, 0 |
| `settlement_entry` 행 | 2 | 2 |
| `settlement_entry_event` 행 | 2 | 0(표 삭제) |
| `settlement_entry_event_cursor` 행 | 1 | 0(표 삭제) |
| 투영 DB 표 4개 | 존재 | 존재 |
| `settlement_projection_entry`, `settlement_projection_seller` 행 | 1, 1 | 1, 1 |

- SQL 출력은 `DROP TRIGGER`, `DROP FUNCTION`, `DROP TABLE`, `DROP TABLE`, `DROP FUNCTION`, `DELETE 1`, 오류 0건
- 스크립트는 원본 DB의 outbox 트리거, 함수 2개, 표 2개와 Flyway version 41 행만 지우고 원장 항목과 별도 투영 DB의 표와 행은 변경 0건. 투영 DB의 데이터를 되돌리는 전체 투영 rollback은 이 스크립트 범위 밖
- 같은 jar를 rollback 뒤 재기동하면 Flyway 12.4.0 검증 오류로 healthy가 되지 않음: `Detected resolved migration not applied to database: 41. To allow executing this migration, set -outOfOrder=true.` Flyway가 V42~V87을 이미 적용한 상태에서 V41 기록만 지웠고 기본 `outOfOrder`가 false이기 때문
- rollback 스크립트 주석의 "같은 이미지가 다시 V41를 적용하게 한다"는 당시 Flyway 설정에서는 불성립, 이후 `spring.flyway.out-of-order=true` 기본 설정과 재적용 시험을 [EXP-241](EXP-241-flyway-rollback-reapply.md)에서 추가하며, relay 기동 0건

## GUI와 프로파일

- Grafana 12.1.1과 공식 image renderer, 대시보드 [`paypal-real-load.json`](../../load-tests/paypal-real-load/grafana/dashboards/paypal-real-load.json), 캡처는 `default-path` run에서만 `EVIDENCE=1`로 수집
- 작업 폴더 파일 사본 `.local/out/exp240/png/`
  - `load-done.png`: 주문 4건과 환불 process, 두 outbox `DONE`이 시간에 따라 오르는 모양, sha256 `225c685ad9c571efceb271c12f8fe5cd2b66d3a8fe7e85b4a451fe91663f8971`
  - `load-final-state.png`: `checkout_payment_process` 4행과 환불 준비, process, 두 outbox 2행이 `DONE`, sha256 `825f9b9609e88a4ba0734dfceaa78288f97c69af3f3e0022009574a411da43ee`
- Kafka 장애와 orderpay run은 `EVIDENCE=0`이라 Grafana PNG 0장

## 한계

- 단일 호스트, 시나리오별 run 1회, 통계적 유의성과 용량 주장 0건
- 호스트 오염: 모든 run의 시작 load1이 `default-path` 20.77, `kafka-stop2b` 24.51(최대 30.44), `kafka-controller2` 26.00(최대 27.25), `orderpay-control` 33.07로 기준 8 초과. 시간 값은 맥락용이고 중복 0, 수렴, 유실 0, 예약 해제 같은 건수와 상태는 시간 값과 무관
- 기본 경로는 주문 4건과 환불 2건, 주문 단위 결제는 주문 2건과 환불 1건의 소규모 표본. 기본값 전환 뒤 전체 회귀와 대규모 부하는 이 실험 범위 밖
- 기본 경로 실행은 `KAFKA_DEFAULT_FLAGS=1`로 broker와 topic을 먼저 만들고 앱에는 flag와 bootstrap 환경 변수 입력 0건, 하네스 `start-app.sh`는 자체 `env -i` 목록에 outbox, async flag를 넣지 않고 `application.yml` 기본값 true를 사용, 앱 환경 변수 전체 목록을 별도 덤프한 기록은 0건이고 하네스 출력 줄로 확인
- Kafka 장애는 `docker stop -t 0`과 `docker start`로 관찰, broker `kill -9`는 [EXP-244](EXP-244-kafka-kill-and-million-rows.md)에서 추가. broker 1대 네트워크 격리는 [EXP-246](EXP-246-kafka-network-isolation.md)에서 관찰, 디스크 정지와 정지 시간 연장은 실행 0건
- broker 2개 정지 run에서 payment 결과 topic 같은 event-id 중복 record 2건(record 3개)과 consumer inbox duplicate outcome 2건이 발생, 토픽 record 수준 중복 0 주장 0건이고, Sandbox와 DB, inbox 적용 결과 기준 Business 중복 0, 어떤 재시도 경로가 중복 발행을 만들었는지 분리 시험 0건
- broker 2개 정지 run의 controller quorum 상실은 `kafka2`와 `kafka3` 정지 1회 관찰, broker `kill -9`의 controller 1대와 broker 2대 정지는 [EXP-245](EXP-245-kafka-controller-and-two-broker-kill.md)에서 추가, 정지 시간이 길어져 lease가 만료되거나 broker가 DLQ로 넘어가는 경우는 실행 0건
- 두 Kafka 장애 run 모두 outbox `attempts` 열은 최대 1이고 2 이상 행 0. 재시도 횟수가 이 열에 남지 않는 구조라 relay 실패 횟수는 앱 로그의 relay 실패 WARN 1줄과 producer 재시도 줄(2개 정지 8, controller 정지 1)로만 확인
- 활성 controller 정지는 `kafka-controller2`가 활성 controller node 2를 정지한 1회. 예비 `kafka-controller` run은 kafka1을 정지했고 활성 controller 노드 기록 0건이라 정본에서 제외
- campaign 취소와 만료는 결제 제출 전 `RESERVED` 주문만 관찰. `PAYMENT_SUBMITTED`나 `AUTHORIZED` 뒤 취소, PayPal void, capture와 경쟁하는 취소와 만료, checkout 경로(`checkout_payment_process`)의 취소와 만료는 실행 0건
- 만료는 대상 주문의 `checkout_expires_at`만 SQL로 과거로 옮겨 1초 sweep을 관찰. 10분 자연 만료와 clock 이동은 실행 0건
- 취소와 만료 경로는 `order_payment_process` 행을 만들지 않았으므로 process의 `CANCELLED` 또는 `EXPIRED` outcome 수렴은 이 실험에서 관찰 0건
- V41 rollback 시험의 투영 DB 표는 모듈의 settlement-projection migration SQL을 psql로 직접 적용해 만들었고 투영 role JVM과 Kafka 소비자 기동 0건. 원본 outbox 트리거와 cursor는 2건과 1행의 최소 시드, relay 기동 상태와 대용량 데이터에서의 rollback 시간은 실행 0건
- V41 rollback 뒤 이전 release jar 기동은 실행 0건, 같은 jar의 `outOfOrder=true` 재적용은 [EXP-241](EXP-241-flyway-rollback-reapply.md)에서 시험
- Grafana 패널 PNG는 기본 경로 2장만 수집, Kafka 장애와 V41 run의 대시보드 캡처 0건

## 재현

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@25 DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_RYUK_DISABLED=true
# 현재 jar 빌드
./gradlew --no-daemon :Atlas-application:bootJar -x test
# 기본값 event 경로(flag 환경 변수 0건, kafka 는 기본 bootstrap 포트 9092)
REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 SKIP_BUILD=1 ATLAS_APP_JAR=$PWD/Atlas-application/build/libs/Atlas-application.jar \
  PHASES=load N_ORDERS=4 CONCURRENCY=2 REFUND_EVERY=2 KAFKA=1 KAFKA_PORT=9092 KAFKA_DEFAULT_FLAGS=1 bash load-tests/paypal-real-load/run-local.sh
# broker 2개 정지 20초
REAL_SANDBOX_OPT_IN=YES SKIP_BUILD=1 ATLAS_APP_JAR=$PWD/Atlas-application/build/libs/Atlas-application.jar \
  PHASES=kafka KAFKA=1 KAFKA_BROKERS=3 KAFKA_ORDERS=6 KAFKA_REFUNDS=4 KAFKA_PAUSE_SECONDS=20 KAFKA_STOP_COUNT=2 CONCURRENCY=2 bash load-tests/paypal-real-load/run-local.sh
# 활성 controller broker 정지 20초
REAL_SANDBOX_OPT_IN=YES SKIP_BUILD=1 ATLAS_APP_JAR=$PWD/Atlas-application/build/libs/Atlas-application.jar \
  PHASES=kafka KAFKA=1 KAFKA_BROKERS=3 KAFKA_ORDERS=6 KAFKA_REFUNDS=4 KAFKA_PAUSE_SECONDS=20 KAFKA_STOP_CONTROLLER=1 KAFKA_STOP_COUNT=1 CONCURRENCY=2 bash load-tests/paypal-real-load/run-local.sh
# campaign 주문 취소와 만료
REAL_SANDBOX_OPT_IN=YES SKIP_BUILD=1 ATLAS_APP_JAR=$PWD/Atlas-application/build/libs/Atlas-application.jar \
  PHASES=orderpay ORDERPAY_ORDERS=2 ORDERPAY_REFUNDS=1 ORDERPAY_CANCEL_ORDERS=1 ORDERPAY_EXPIRE_ORDERS=1 CONCURRENCY=2 \
  KAFKA=1 KAFKA_PORT=9092 KAFKA_DEFAULT_FLAGS=1 bash load-tests/paypal-real-load/run-local.sh
# V41 rollback 은 앱 DB migration 완료 뒤 psql -v ON_ERROR_STOP=1 -1 -f scripts/db/rollback/V41__undo_settlement_entry_event_outbox.sql
```

- 필요: git 제외 `.env.local`의 Sandbox 자격 증명과 구매자 계정, Docker, JDK 25, node, `measure-lock.sh`(스크립트가 잡고 풂)
- 결과 위치: `RESULTS_DIR`, 원자료(`summary.json`, 주문별 JSON, Grafana PNG, V41 전후 state 파일)의 저장소 업로드 0건
- 이 문서의 표가 숫자의 정본, 원자료 삭제 시 위 명령과 하네스, V41 psql 절차로 재생성

## 결론

- flag 환경 변수 0건으로 실행한 jar 기본값 경로에서 주문 4건과 환불 2건이 Kafka outbox와 결과 event consumer를 거쳐 수렴하고 두 outbox와 `event_inbox`가 `DONE`, Sandbox와 DB 중복 0
- Kafka 3 broker에서 broker 2개 정지 20초와 활성 controller 정지 20초 모두 relay 실패 1줄과 producer 재시도 뒤 재기동으로 자동 수렴하며 DLQ 0, lag 0, 발행 event-id 유실 0. broker 2개 정지 run은 payment topic 중복 record 2건이 inbox duplicate 2로 흡수되어 Business 중복 0 유지
- 결제 전 campaign 주문의 취소와 만료는 주문 `CANCELLED`와 `EXPIRED`, ticket `CHECKOUT_FAILED`와 `EXPIRED`, 예약 `RELEASED`, `payment_attempt` `NOT_STARTED`로 수렴하고 capture와 환불 0, `order_payment_process` 행 0
- V41 rollback SQL은 오류 없이 원본 DB의 trigger, 함수 2개, 표 2개와 Flyway version 41 행을 지우고 원장과 투영 DB는 유지하지만, 같은 jar 재기동은 Flyway 검증 오류로 실패. 전체 투영 rollback이 아니라 원본 outbox 제거 + 재적용 가능성 경고 대상
- 성능 개선 주장 0건, 용량 주장 0건

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| flag 환경 변수 0건으로 실행한 기본값 경로에서 주문 4건과 환불 2건이 수렴하고 두 outbox와 `event_inbox`가 `DONE`, 중복 0 | `default-path` 검증 9건, 하네스 env 출력 `<없음>`, Sandbox 직접 조회 | 측정 1회 |
| Kafka broker 2개 정지 20초 중 환불 2건이 재시도 없이 수렴하고 outbox 4행 `DONE`, DLQ 0, lag 0, event-id 유실 0. payment topic 중복 record 2건과 inbox duplicate 2건은 발생하고 Sandbox와 DB 중복 0 | `kafka-stop2b` 검증 15건과 topic 덤프, consumer duplicate metric | 측정 1회 |
| 활성 controller broker(node 2) 정지 20초 중 환불 2건이 재시도 없이 수렴하고 outbox 4행 `DONE`, DLQ 0, lag 0, event-id 유실 0과 토픽 record 중복 0 | `kafka-controller2` 검증 15건, `KAFKA_ACTIVE_CONTROLLER_NODE=2` | 측정 1회 |
| campaign 주문 취소와 만료가 terminal 상태로 수렴하고 capture, 환불, Sandbox 주문 생성, capture 분개, 정체와 `FAILED` process 0 | `orderpay-control` 검증 11건과 취소·만료 관찰 | 측정 1회 |
| V41 rollback SQL이 오류 없이 outbox 트리거, 함수 2개, 표 2개, Flyway 41 행을 지우고 원장과 투영 DB 표·행을 유지 | `v41-rollback` 전후 state와 SQL 출력 | 측정 1회 |
| V41 rollback 뒤 같은 jar 재기동이 Flyway 검증 오류로 실패 | `v41-rollback` 재기동 로그 | 측정 1회 |
| 성능 개선과 용량 | 미해당 | 주장 0건 |

## 검증 상태

- 실행한 시험: `default-path` 9/9, `kafka-stop2b` 15/15, `kafka-controller2` 15/15, `orderpay-control` 11/11, V41 rollback 종료 코드 0과 재기동 실패 관찰, 전부 실제 PayPal Sandbox 또는 실제 Docker PostgreSQL
- 시간 값의 신뢰: 모든 run이 호스트 load1 20.77~33.07 오염 구간이라 시간 값 맥락용, 중복 0, 수렴, 유실 0, 예약 해제, 상태 종료 건수와 상태는 근거
- 범위: flag 기본값 경로 주문 4건과 환불 2건, broker 2개와 controller 정지 각 1회, campaign 취소와 만료 각 1건, V41 rollback 시드 항목 2건과 투영 1행
- 실행 0건: 10분 자연 만료, 결제 제출 뒤 취소와 void, checkout 경로 취소·만료, Kafka 장시간 정지와 중복 발행 원인 분리, V41 rollback 뒤 이전 release 기동과 `outOfOrder` 설정
- 증거: Grafana 패널 PNG 2장을 작업 폴더에 보관, Kafka 장애와 V41 run 캡처 0장, 이 문서의 표가 숫자의 정본
