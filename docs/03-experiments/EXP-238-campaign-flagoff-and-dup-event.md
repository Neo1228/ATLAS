# EXP-238: flag false campaign과 중복 발행 원인

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU 3(주문 단위 결제 worker), S/P `S0/P0`
- 상태: 관찰 완료, 실제 PayPal Sandbox, 단일 호스트, flag false run 1회(9/9 통과), 중복 발행 재현 시험 2회 통과, 운영 코드 변경 0건
- 날짜: 2026-12-18
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [#1363](https://github.com/Neo1228/ATLAS/issues/1363), [#1364](https://github.com/Neo1228/ATLAS/issues/1364), [EXP-233](EXP-233-real-paypal-load-and-fault.md), [EXP-234](EXP-234-kafka-order-path-saturation.md), [ADR-0211](../02-decisions/adr/ADR-0211-refund-payment-outbox.md), [ADR-0212](../02-decisions/adr/ADR-0212-payment-refund-result-outbox.md), [ADR-0157](../02-decisions/adr/ADR-0157-prioritized-load-shedding.md), [runbook](../02-decisions/eda-cutover-runbook.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능 검증과 원인 확인) |
| rate | 미해당 (Sandbox rate limit 보호를 위해 worker 수 고정, 요청 속도 지정 0건) |
| VU/thread | campaign 주문 3 worker(구매자 3명), 중복 발행 재현 시험은 단일 producer와 broker 1개 |
| duration | campaign 주문과 환불 약 31초, 중복 발행 시험은 class당 약 8초 |
| dataset | campaign 주문 6건과 환불 2건, SKU 1개, 단가 1,000원, 수량 1; 중복 시험은 record 2개(event-id 2개) |
| 공식 | 공식 미적용 (용량 산출 0건) |
| 판정 | campaign flag false 경로는 검증 항목 9건 통과, 중복 발행 시험은 같은 event-id record 2건 관찰 |
| 한계 | 단일 호스트, run 1회, 호스트 load1 오염 구간, 중복 시험은 producer와 publisher 계층만 확인 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- 질문 1: 이전 release `b2525611` jar에서 세 payment-process flag를 false로 두고 campaign ticket 주문 경로(`orderpay`)를 새 DB에서 돌릴 때 주문 6건과 환불 2건이 수렴하고, 세 process 표가 0행인가
- 질문 2: [EXP-234](EXP-234-kafka-order-path-saturation.md)의 payment topic 중복 발행 1건(record 11건, event-id 10개, partition 0 offset 1과 2)은 producer 비-idempotence 결함인가, relay 재전송에 따른 at-least-once 결과인가, consumer inbox가 eventId로 흡수하는가
- 질문 3: [EXP-234](EXP-234-kafka-order-path-saturation.md)의 결제 제출 포화에서 `LOAD_SHED`가 먼저 나타나는 원인(CRITICAL priority 상한 8, 0.5초 latency target, Sandbox create-order 약 1.1초)의 문서화 가능 여부

## 가설

- H1: `b2525611` jar의 flag false 경로는 campaign 주문 6건과 환불 2건을 중복 없이 `PAID`와 `COMPLETED`로 수렴하고, 세 process 표는 0행
- H2: payment topic 중복은 producer의 idempotence 부재가 아니라 relay 전송 시한 만료 뒤 같은 eventId 재발행이며, producer는 이미 `acks=all`, `enable.idempotence=true`이고 consumer inbox가 eventId로 중복을 흡수
- H3: `LOAD_SHED`는 Sandbox 한도가 아니라 앱 adaptive limit이 낮은 latency target 때문에 내려간 결과(설정 변경 0건)
- 반증 조건: campaign run 검증 항목 1건 이상 실패, 또는 중복 재현 시험에서 재발행 record 1건만 기록

## 조건

### flag false campaign 경로

- worktree 기준: `c78705a6`(main), 하네스 [`load-tests/paypal-real-load/`](../../load-tests/paypal-real-load/)의 `orderpay` 단계와 `FLAG_OFF=1`
- 앱 jar: 이전 release `b2525611`의 `bootJar -x test`, sha256 `9ed80e7cdcf743e82aebc3d2bc9e1b7094b1de8e7e719b8a2dbfb143c81c293f`([EXP-233](EXP-233-real-paypal-load-and-fault.md)과 같은 jar를 재사용, [EXP-234](EXP-234-kafka-order-path-saturation.md)와 같은 값)
- flag: `ATLAS_CHECKOUT_PAYMENT_PROCESS_ENABLED=false`, `ATLAS_ORDER_PAYMENT_PROCESS_ENABLED=false`, `ATLAS_REFUND_PAYMENT_PROCESS_ENABLED=false`
- 구성: 호스트 ATLAS 1개(JDK 25), 새 앱 PostgreSQL 18.6, Mailpit, 모놀리스 재고, 실제 PayPal Sandbox 직접 연결, 구매자 승인은 headless Chromium, FX는 `SYNTHETIC_FIXTURE` 1,400 KRW/USD
- 단계 변수: `ORDERPAY_ORDERS=6`, `ORDERPAY_REFUNDS=2`, `CONCURRENCY=3`
- 호스트 부하: 측정 시작 load1 20.39, run 중 최대 23.64로 다른 프로젝트의 CPU 부하 구간. 시간 값은 맥락용이고, 중복과 수렴, process 표 0행 같은 불변식은 그대로 근거
- campaign 설정과 endpoint 목록: `b2525611` jar에서 판매자 SKU admission policy 설정, campaign 생성과 open, 구매자 대기열 참가, ticket checkout, 결제 제출, 승인 return, 환불 요청이 모두 성공(설정 실패 0건), `b2525611`에 campaign controller와 `order_payment_process` migration V76이 기동

### 중복 발행 원인 분석과 재현 시험

- 운영 코드 경로
  - [`PaymentRefundResultEventConfiguration`](../../Atlas-application/src/main/java/com/atlas/application/config/PaymentRefundResultEventConfiguration.java#L37-L56): payment topic producer 설정은 `acks=all`, `enable.idempotence=true`, `compression=lz4`, `delivery.timeout.ms=sendTimeout`(기본 `PT10S`), `request.timeout.ms=sendTimeout/2`(5초), `max.block.ms=sendTimeout`, `linger.ms=5`
  - [`EventBrokerPublishers.BatchSender`](../../Atlas-application/src/main/java/com/atlas/application/provider/event/EventBrokerPublishers.java#L60-L127): 전송 대기 시한은 `sendTimeout+1초`(기본 11초). `KafkaTemplate.send`로 레코드를 낸 뒤 `flush`와 `allOf(...).get(awaitTimeout)`을 기다리고, 실패나 시간 초과면 `IllegalStateException`을 던져 relay가 outbox 행을 완료 처리하지 못하도록 설정
  - [`PaymentRefundResultOutboxServiceImpl.relay`](../../Atlas-payment/src/main/java/com/atlas/payment/service/impl/PaymentRefundResultOutboxServiceImpl.java#L47-L64): 발행이 예외로 끝나면 `outbox.defer`로 lease를 풀고 다음 시도를 `retry-base`(기본 1초) 뒤로 미룸. relay poll 주기 0.1초라 다음 poll에서 같은 행을 다시 claim하고 같은 eventId로 다시 발행
  - [`PaymentRefundResultEventConsumer`](../../Atlas-application/src/main/java/com/atlas/application/service/PaymentRefundResultEventConsumer.java#L69-L78): `inbox.claim(CONSUMER, eventId, ...)` 결과가 `DUPLICATE`이면 `atlas.payment.outbox.consumer.outcomes{outcome=duplicate}`만 올리고 offset을 acknowledge한 뒤 `events.apply` 호출 0건
- 재현 시험: [`PaymentRefundResultEventRelayFaultIntegrationTest`](../../Atlas-application/src/test/java/com/atlas/application/PaymentRefundResultEventRelayFaultIntegrationTest.java) 추가
  - 구성: Testcontainers Kafka 3.9.1 단일 broker, 토픽 1 partition, `PaymentRefundResultEventConfiguration`을 그대로 써서 `sendTimeout=PT2S` producer를 만들고 `EventBrokerPublishers.PaymentRefundResult`로 발행
  - 절차: 정상 발행 1건(warmup)으로 메타데이터와 연결을 만든 뒤 broker 컨테이너를 `docker pause`, 대상 event 1건 발행 시도가 `IllegalStateException`으로 실패할 때까지 대기, 컨테이너 `unpause`, 같은 event를 다시 발행, 토픽 처음부터 소비해 같은 event-id record 수를 확인
  - 실행: `./gradlew --no-daemon :Atlas-application:test --tests com.atlas.application.PaymentRefundResultEventRelayFaultIntegrationTest` 2회(첫 실행 4.248초, `--rerun-tasks` 재실행) 모두 통과, 시험 method 1건, 실패 0건

## flag false campaign 결과

실행 `flagoff-campaign1`: `b2525611` jar, 세 flag false, 새 DB, run 1회

| 구간 | n | p50(ms) | p95(ms) | 최대(ms) |
|---|---|---|---|---|
| ticket 참가, 주문 시작, FX fixture | 6 | 215 | 503 | 503 |
| 결제 제출(실제 Sandbox 주문 생성 포함) | 6 | 1,322 | 2,015 | 2,015 |
| 구매자 승인(headless Chromium, 앱 밖) | 6 | 6,869 | 10,701 | 10,701 |
| 승인 return(실제 Sandbox capture 포함) | 6 | 4,497 | 5,450 | 5,450 |
| capture 응답 뒤 `PAID`까지 | 6 | 62 | 113 | 113 |
| 환불 요청 API(실제 Sandbox 환불 포함) | 2 | 2,377 | 2,491 | 2,491 |
| 환불 요청부터 수렴까지 | 2 | 2,490 | 2,623 | 2,623 |

| 항목 | 값 |
|---|---|
| 주문 6건 | 전부 `PAID`, 오류 0, 승인 재시도 0, capture HTTP 200 6건, 벽시계 약 31초 |
| ticket 상태 | 대기열 참가 때 6건 `CHECKOUT_ACTIVE`, 종료 뒤 구매자별 token 조회 6건 `CHECKOUT_SUBMITTED` |
| 세 process 표 | `order_payment_process` 0행(P2), `checkout_payment_process` 0행(관찰), `refund_payment_process` 행 0(환불 상태의 `rpStatus` 빈 값, FAILED 0행). flag false 단일 transaction 경로를 지난 증거 |
| Sandbox capture 객체 | 주문 6건 전부 정확히 1건, 2건 이상 0건, 0건 0건 |
| 환불 2건 | HTTP 200 2건, 최종 `refundStatus=FULLY_RECORDED`, `paymentStatus=COMPLETED`, `payment_refund_operation` `COMPLETED`, process 행 빈 값 |
| Sandbox 환불 객체 | 2건(주문당 1건), 주문당 2건 이상 0건 |
| DB 중복 4종 | checkout당 attempt 2행 이상 0, capture journal 2건 이상 0, 환불 요청 수 초과 operation 0, 같은 key 환불 2행 이상 0 |
| 종료 뒤 정체 행 | process 6종과 outbox 2종 `PENDING` 0, `FAILED` 0, backlog 표본 최대 0 |
| 검증 | 9/9 통과(P1, P2, P3 1건, P4 6건) |

- `flagoff1`([EXP-234](EXP-234-kafka-order-path-saturation.md))은 checkout 경로 주문 4건과 환불 2건의 flag false, 이 실행은 campaign ticket 주문 경로의 flag false
- 새 DB 밖의 DB 상태 rollback 호환성 주장 0건, 주문 취소와 만료 경로 실행 0건

## payment topic 중복 발행

- 재현 시험 결과: warmup event-id record 1건, 대상 event-id record 2건. 첫 발행은 broker pause 중 `delivery.timeout.ms`(시험 2초, 운영 10초) 만료로 실패, unpause 뒤 같은 event-id를 다시 발행하자 첫 전송분과 재발행분이 모두 토픽에 기록
- 기전: relay는 전송 실패로 본 행을 `defer`한 뒤 1초 뒤 다시 claim해 같은 eventId로 새 producer batch를 만듦, 첫 produce 요청은 pause 동안 broker 소켓에 남음가 unpause 뒤 append되고, 재발행 batch도 새 sequence/epoch로 append. `enable.idempotence=true`는 같은 batch의 내부 재전송을 sequence 단위로 중복 제거할 뿐이라 시한 만료 뒤 애플리케이션이 다시 만든 batch는 막지 못하는 구조
- EXP-234 관찰과 정합: `kafka2` payment topic의 같은 event-id가 partition 0 offset 1과 2에 인접 기록(record 11건, event-id 10개). pause 15초가 `delivery.timeout.ms` 10초보다 길고 relay `retry-base` 1초가 그 안에 재전송을 넣는 조건
- 해소: 이미 `acks=all`, `enable.idempotence=true`이고 [ADR-0211](../02-decisions/adr/ADR-0211-refund-payment-outbox.md)의 중복 전달은 consumer inbox와 payment idempotency key로 흡수하는 계약. EXP-234 `kafka2`에서 consumer `duplicate` outcome 1회, Sandbox 환불 10건, DB 중복 0, 주문 환불 반영 1회 관찰
- 운영 코드 변경 0건: producer 설정은 이미 idempotent이고 중복은 at-least-once relay의 정상 결과. 발행 자체의 exactly-once가 필요하면 transactional producer나 발행 전용 dedup이 필요하나 이번 범위와 근거 밖

## LOAD_SHED 포화 관찰

- [EXP-234](EXP-234-kafka-order-path-saturation.md)의 `saturation1`~`saturation4` 결과 요약: 결제 제출(`POST /api/checkouts/*/payment`)은 `CRITICAL` priority, 상한은 8에서 시작해 latency target 0.5초를 넘으면 최소 2(상한의 4분의 1)까지 내려가고 70% 아래에서 증가
- 실제 Sandbox create-order 지연은 약 1.1초(제출 p50 1.1~1.2초)로 0.5초 target보다 길어, 동시 제출이 4~6건을 넘으면 adaptive limit이 내려가고 `503 LOAD_SHED`가 시작(`saturation4` worker 4 오류 0, worker 6 오류 비율 18.1%; `saturation1` worker 6 39.4%)
- 반대 근거: 상한을 8로 고정한 `saturation2`는 in-flight 최대 8에서 거절 1,202건과 성공 6.41회/초, 거절을 끈 `saturation3`은 24 worker까지 429와 5xx 0건에 19.70회/초. Sandbox 한도가 아니라 앱 설정이 먼저 거절을 낸 결과
- 결정: 설정 변경 0건. provider 호출 경로의 latency target 분리나 값을 올린 재실험은 후속 검토 후보([EXP-234](EXP-234-kafka-order-path-saturation.md)의 `D-310`과 같은 판단)

## 해석

- 질문 1: `b2525611` jar의 세 payment-process flag false 경로에서 campaign 주문 6건이 `PAID`, 환불 2건이 `COMPLETED`로 수렴하고 세 process 표가 0행. H1은 관찰 범위에서 성립(1회)
- 질문 2: 중복 발행은 producer idempotence 부재가 아니라 broker pause가 전송 시한을 넘긴 뒤 relay가 같은 eventId를 새 batch로 재발행한 결과, H2는 코드 경로와 재현 시험 2회로 확인. consumer inbox가 eventId로 중복을 흡수하므로 비즈니스 효과는 1회
- 질문 3: `LOAD_SHED` 시작 원인은 adaptive latency target 0.5초와 Sandbox create-order 약 1.1초의 차이이고 설정 변경 0건. H3 성립
- 운영 영향: flag false 이전 release의 campaign 경로도 새 DB에서 통과. payment topic 중복은 inbox 중복 제거 전제로 at-least-once 유지, 발행 설정 변경 필요성 0건

## 한계

- campaign flag false: run 1회, 새 DB, 판매자 SKU 1개, 구매자 3명, 주문 취소와 만료, 장애 주입, `b2525611` 이전 release로의 되돌림, DB 상태 rollback 호환성은 실행 0건
- 호스트 부하: 시작 load1 20.39, 최대 23.64로 다른 프로젝트 부하 구간. 시간 값은 맥락용, 중복과 수렴, process 표 0행은 불변식이라 그대로 근거
- 중복 발행 재현 시험: producer와 publisher 계층만 확인(relay scheduler와 DB outbox, consumer inbox는 코드와 EXP-234 실제 run 근거), 시험 토픽은 partition 1, 운영은 partition 3. 시험 `sendTimeout=PT2S`, 운영은 기본 `PT10S`와 pause 15초
- 중복 발행의 원인 확정은 1회 관찰(`kafka2`)과 시험 2회의 정합. broker kill, 다중 broker, 재시작, transactional producer는 실행 0건
- `flagoff-campaign1`은 `orderpay` 단계의 P2가 `order_payment_process` 0행을 직접 검사하고, `checkout_payment_process`는 관찰, `refund_payment_process`는 환불 상태 left join의 빈 값으로 확인. 세 표를 한 번에 세는 검사는 `load` 단계의 `L4` 1곳
- LOAD_SHED 수치는 [EXP-234](EXP-234-kafka-order-path-saturation.md)의 기존 run 인용이고 이 실험에서 재실행 0건

## 재현

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@25 DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_RYUK_DISABLED=true
# 이전 release jar, campaign ticket 주문 경로, 세 payment-process flag false
REAL_SANDBOX_OPT_IN=YES ATLAS_APP_JAR=<b2525611 jar> FLAG_OFF=1 \
  APP_EXTRA_ENV_ADD="ATLAS_CHECKOUT_PAYMENT_PROCESS_ENABLED=false ATLAS_ORDER_PAYMENT_PROCESS_ENABLED=false ATLAS_REFUND_PAYMENT_PROCESS_ENABLED=false" \
  PHASES=orderpay ORDERPAY_ORDERS=6 ORDERPAY_REFUNDS=2 CONCURRENCY=3 \
  bash load-tests/paypal-real-load/run-local.sh
# broker pause 뒤 같은 eventId 재발행 재현 시험(Testcontainers Kafka)
./gradlew --no-daemon :Atlas-application:test \
  --tests com.atlas.application.PaymentRefundResultEventRelayFaultIntegrationTest
```

- 필요: git 제외 `.env.local`의 Sandbox 자격 증명과 구매자 계정, Docker(Colima), JDK 25, node, 호스트 전체 측정 잠금
- 결과 위치: 작업 폴더의 결과 폴더(`flagoff/summary.json`, `flagoff/orderpay-orders.json`, `dup-event/TEST-*.xml`), 저장소 업로드 0건
- 이 문서의 표가 숫자의 정본, 원자료 삭제 시 위 명령으로 재생성

## 결론

- 이전 release `b2525611`의 세 flag false 경로는 campaign 주문 6건과 환불 2건을 새 DB에서 수렴하고, 세 process 표 0행으로 단일 transaction 경로를 지남(9/9 통과)
- payment topic 중복 발행은 이미 idempotent producer임에도 전송 시한 만료 뒤 relay가 같은 eventId를 새 batch로 재발행하는 at-least-once 결과. consumer inbox가 eventId로 흡수하며 운영 코드 변경 0건
- `LOAD_SHED`는 CRITICAL 상한 8과 0.5초 latency target이 약 1.1초 Sandbox create-order 지연보다 낮아 먼저 발생. 설정 변경 0건

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| `b2525611` jar flag false 경로에서 campaign 주문 6건과 환불 2건 수렴, 세 process 표 0행 | `flagoff-campaign1` 검증 9건, DB와 Sandbox 직접 조회 | 측정 1회(새 DB, 부하 오염 구간이라 시간 값은 맥락용) |
| campaign 주문 capture 1건/주문, 환불 1건/주문 | Sandbox capture 6건 exactlyOne, 환불 2건, DB 중복 4종 0 | 측정 1회 |
| payment topic 중복은 전송 시한 만료 뒤 relay 재발행 | 코드 4곳과 Testcontainers 시험 2회 통과(같은 event-id record 2건), EXP-234 `kafka2` offset 1과 2 | 시험 2회, 실제 관찰 1회 |
| producer는 이미 idempotent이고 운영 코드 변경 0건 | `PaymentRefundResultEventConfiguration`의 `acks=all`, `enable.idempotence=true`, `delivery.timeout.ms=sendTimeout` | 코드 확인 |
| 중복 전달을 consumer inbox가 eventId로 흡수 | `PaymentRefundResultEventConsumer`의 `DUPLICATE` 분기, EXP-234 `kafka2` duplicate outcome 1 | 코드 확인, 실제 관찰 1회 |
| 결제 제출 `LOAD_SHED`는 adaptive latency target 때문 | EXP-234 `saturation2`~`saturation4` 지표 | 기존 측정 인용, 재실험 0건 |
| 성능 개선, 지연 개선, exactly-once 발행 | 미해당 | 주장 0건 |

## 검증 상태

- 실행한 시험: campaign flag false `flagoff-campaign1` 9/9 통과(실제 PayPal Sandbox), 중복 발행 재현 `PaymentRefundResultEventRelayFaultIntegrationTest` 2회 통과(Testcontainers Kafka)
- 중복 결론 근거: producer와 relay 코드 4곳의 설정, 분기 확인, broker pause 시험에서 같은 event-id record 2건, EXP-234 `kafka2` topic 덤프와 duplicate outcome 1
- 호스트 부하: `flagoff-campaign1`은 시작 load1 20.39와 최대 23.64로 오염 구간, 시간 값은 맥락용이며 수렴과 중복 불변식은 그대로 근거
- 범위 밖: campaign 주문 취소와 만료, flag false 장애 주입, DB 상태 rollback 호환성, broker kill과 다중 broker, transactional producer는 실행 0건
- 원자료: 작업 폴더의 결과 폴더에만 보관(`flagoff/summary.json`, `flagoff/orderpay-orders.json`, `dup-event/TEST-*.xml`), 이 문서의 표가 정본
- 운영 코드 변경: 0건. 추가 파일은 하네스 시험 `PaymentRefundResultEventRelayFaultIntegrationTest` 1개
