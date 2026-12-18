# EXP-237: DB 단절, SIGTERM, 3 broker Kafka

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU 3(순차 worker), S/P `S0/P0`
- 상태: 측정 완료, 실제 PayPal Sandbox, 단일 호스트, 시나리오별 run 1회, 검증 항목 전부 통과(호스트 load1 오염 구간 포함, 한계 절 참고)
- 날짜: 2026-12-18
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [#1363](https://github.com/Neo1228/ATLAS/issues/1363), [#1364](https://github.com/Neo1228/ATLAS/issues/1364), [EXP-233](EXP-233-real-paypal-load-and-fault.md), [EXP-234](EXP-234-kafka-order-path-saturation.md), [EXP-235](EXP-235-readmodel-separation-and-network-partition.md), [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md), [ADR-0120](../02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md), [ADR-0219](../02-decisions/adr/ADR-0219-cross-module-transaction-split.md), [ADR-0220](../02-decisions/adr/ADR-0220-separate-runtime-execution-result.md), [ADR-0221](../02-decisions/adr/ADR-0221-readmodel-separate-runtime-result.md), [runbook](../02-decisions/eda-cutover-runbook.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능 검증과 소규모 부하) |
| rate | 미해당 (Sandbox rate limit 보호를 위해 worker 3개가 순차 처리, 요청 속도 지정 0건) |
| VU/thread | 3 worker(worker당 구매자 계정 1개), 환불 4건 동시 요청 1회와 5건 동시 요청 1회 |
| duration | dbpartition run 약 3분(단절 20초 2회), sigterm run 약 2~3분(정상 종료 2회), kafka 3 broker run 약 3분(broker stop 20초 1회) |
| dataset | 시나리오마다 주문 6건과 환불 4건, kafka 3 broker는 주문 20건과 환불 10건(대조 5건, 장애 5건), SKU 1개, 단가 1,000원, 수량 1 |
| 공식 | 공식 미적용 (용량 산출 0건) |
| 판정 | 검증 항목 통과 여부(중복 0, 수렴, 정체 행 0, DLQ 0, 이벤트 유실 0) |
| 한계 | 단일 호스트, 시나리오별 1회, 구매자 승인은 headless Chromium, dbpartition과 kafka 3 broker 시간 값은 호스트 load1 오염 구간 포함 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- [EXP-233](EXP-233-real-paypal-load-and-fault.md)는 앱 PostgreSQL을 `docker pause`로 15초 멈춘 경우만 관찰, [EXP-235](EXP-235-readmodel-separation-and-network-partition.md)는 location runtime 연결의 hang을 관찰
- 질문 1: 앱 JVM과 앱 PostgreSQL 사이 네트워크를 `docker pause`가 아니라 응답 없는 hang으로 20초 끊어도 capture와 환불이 중복 없이 수렴하는가, 그동안 Hikari 풀과 요청은 어떻게 동작하는가
- 질문 2: 같은 시점에 앱 JVM에 SIGTERM(정상 종료)을 보내면 진행 중 요청이 부분 상태 없이 끝나고, 종료 시간과 재기동 뒤 수렴은 얼마인가
- 질문 3: Kafka broker 3개(복제 계수 3, `min.insync.replicas=2`) 구성에서 broker 하나를 20초 stop/start 하는 동안 환불 command outbox와 결과 event outbox가 유실과 중복 없이 소진되는가

## 가설

- H1: 앱 DB hang 20초 동안 capture와 환불 요청은 실패하지만, 해제 뒤 같은 key 재전송으로 Sandbox capture와 환불 중복 0, process와 outbox `PENDING`, `FAILED` 0으로 수렴
- H2: 진행 중 capture와 환불에 SIGTERM을 보내면 graceful shutdown이 in-flight 요청을 마치고(HTTP 200), 강제 종료 없이 종료하고, 재기동 뒤 중복 0과 정체 행 0
- H3: broker 3개 중 하나가 20초 멈춰도 나머지 2개가 `min.insync.replicas=2`를 만족해 outbox 10행과 결과 event outbox 10행이 `DONE`, DLQ 0, 이벤트 유실 0, 중복 0
- 반증 조건: 검증 항목 1건 이상 실패 시 해당 가설 기각

## 조건

- 공통: [EXP-233](EXP-233-real-paypal-load-and-fault.md)과 같은 단일 호스트 ATLAS 1개(JDK 25), 앱 PostgreSQL 18.6, Mailpit, 모놀리스 재고, 실제 Sandbox 직접 연결, 구매자 승인은 headless Chromium, FX는 `SYNTHETIC_FIXTURE` 1,400 KRW/USD
- 현재 jar: `bootJar`, sha256 `f356c767e73ed3889b669cca15a31a6baf59f4cf05b269c5a5346b1a99ae9ad1`([EXP-233](EXP-233-real-paypal-load-and-fault.md), [EXP-234](EXP-234-kafka-order-path-saturation.md)와 같은 값, 앱 코드 변경 0건)
- 앱 종료 설정: `application.yml`의 `server.shutdown: graceful`, `spring.lifecycle.timeout-per-shutdown-phase` 기본 30초(`ATLAS_GRACEFUL_SHUTDOWN_TIMEOUT`)
- Hikari와 DB 제한: 최대 풀 10, `connection-timeout` 500 ms, 서버 측 `statement_timeout` 30초([EXP-233](EXP-233-real-paypal-load-and-fault.md)과 같은 기본값)
- 장애 트리거: 시각이 아니라 DB의 provider 호출 claim(`payment_attempt.provider_call_claim_until`, `payment_refund_operation.provider_call_claim_until`)이 현재 시각보다 뒤인 행이 생긴 순간([ADR-0120](../02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md)), 5초 안에 claim을 못 보면 그냥 장애 적용
- 시나리오 순서: 구매자 3명 승인 완료, return(capture) 3건 동시 전송, claim 확인 즉시 장애, 대조 wave 3건(장애 없음), 환불 4건 동시 요청, claim 확인 즉시 장애

### 앱 DB 네트워크 단절(`dbpartition`)

- Toxiproxy 2.12.0을 앱 JVM과 `app-postgres` 사이에 둠, 앱 `ATLAS_DB_URL`은 proxy의 호스트 포트(`TOXI_DB_PORT`)로 가고 proxy는 `app-postgres:5432`로 전달
- proxy 생성은 `run-local.sh`(toxiproxy API), toxic은 `load-flow.mjs`가 `timeout` toxic(`stream=upstream`, `timeout=0`, 요청 방향)으로 건다, 유지 20초(`DB_PARTITION_SECONDS`)
- 검증용 SQL은 proxy가 아니라 `docker exec`로 컨테이너에 직접 붙어 DB 상태 조회
- 하네스: [`load-tests/paypal-real-load/compose.yaml`](../../load-tests/paypal-real-load/compose.yaml)의 `toxiproxy` 서비스(profile `dbpartition`), `run-local.sh`, `load-flow.mjs`의 `phaseFault`

### SIGTERM 정상 종료(`sigterm`)

- claim 확인 즉시 앱 JVM에 `SIGTERM` 전송, 프로세스가 사라질 때까지 250 ms 간격으로 최대 45초 관찰(30초 graceful 제한보다 김), 그 안에 종료하지 않으면 `SIGKILL` 후 `graceful=false` 기록
- 종료 시간(`exitMs`)과 SIGTERM부터 재기동 healthy까지(`downMs`) 기록, 같은 환경으로 재기동, graceful shutdown 로그 줄 수 기록
- 하네스: `load-flow.mjs`의 `phaseFault('sigterm')`

### 3 broker Kafka

- Apache Kafka 3.9.1 KRaft broker 3개(`kafka1`, `kafka2`, `kafka3`), 각 컨테이너 `mem_limit` 640m, 같은 `CLUSTER_ID`, controller quorum 3
- host JVM은 `KAFKA_PORT`, `KAFKA_PORT+1`, `KAFKA_PORT+2` 세 호스트 포트 bootstrap, broker 간 통신은 `kafka1~3:9092`
- topic 4개(`atlas.refund.events`, `atlas.payment.events`와 각 `.dlq`) partition 3, 복제 계수 3, `min.insync.replicas=2`, broker 기본값도 `KAFKA_DEFAULT_REPLICATION_FACTOR=3`, `KAFKA_MIN_INSYNC_REPLICAS=2`
- 앱 flag: `ATLAS_REFUND_OUTBOX_ENABLED`, `ATLAS_REFUND_OUTBOX_RELAY_ENABLED`, `ATLAS_REFUND_OUTBOX_CONSUMER_ENABLED`, `ATLAS_PAYMENT_OUTBOX_ENABLED`, `ATLAS_PAYMENT_OUTBOX_RELAY_ENABLED`, `ATLAS_PAYMENT_OUTBOX_CONSUMER_ENABLED`, `ATLAS_REFUND_RESULT_EVENT_ASYNC_DELIVERY` 전부 true, shadow 대사 scanner 5초 간격([EXP-234](EXP-234-kafka-order-path-saturation.md)와 같은 값)
- 장애: 환불 장애 wave 5건 요청 뒤 provider 호출 claim이 잡힌 순간 `kafka2` 컨테이너를 `docker stop -t 0`으로 20초(`KAFKA_PAUSE_SECONDS`) 정지, 이후 `docker start`, under-replicated partition 0까지 최대 60초 대기, admin 도구와 topic 덤프는 계속 살아 있는 `kafka1`에서 실행
- 하네스: compose의 `kafka1`~`kafka3`(profile `kafka3`), `run-local.sh`의 `KAFKA_BROKERS=3`, `load-flow.mjs`의 `phaseKafka`(`KAFKA_STOP_CONTAINER`가 있으면 pause 대신 stop/start)

## 결과: 앱 DB 네트워크 단절(hang 20초)

실행 `dbpartition1`, 측정 시작 load1 6.71, run 중 최대 27.42(최대 12 초과 구간 포함, 시간 값 맥락용). 검증 9/9 통과

| 항목 | capture wave(장애) | 대조 wave | 환불 wave(장애) |
|---|---|---|---|
| 요청 수 | 3 | 3 | 4 |
| claim 트리거 확인 | 3건, 135 ms | 0건 | 4건, 328 ms |
| toxic 유지 | 20,004 ms | 0 ms | 20,004 ms |
| API 응답 | HTTP 503 3건(2.28, 2.28, 3.11초) | HTTP 200 3건 | 첫 요청 HTTP 503 4건(2.82~2.98초) |
| 같은 key 재전송 | 0건 | 0건 | HTTP 200 4건(재시도 기록 4건) |
| 수렴(요청 전송 기준) | 51.8, 51.9, 52.0초 | 3.1~3.8초 | p50 47.3초, 최대 47.7초 |
| capture와 환불 응답 뒤 결과 반영(apply) | 48.8~49.8초 | 58~74 ms | 환불 process, outbox `COMPLETED/DONE` |
| process `attempts` | 1 | 1 | 환불 process 1 |
| Sandbox capture, 환불 중복 | 0 | 0 | 0(환불 4건, 주문당 2건 이상 0) |

- DB 중복 4종(`payment_attempt` 2행 이상, capture 분개 2건 이상, 같은 key 환불 요청 2행 이상, 환불 요청 수 초과 `payment_refund_operation`) 전부 0, 종료 뒤 `PENDING` 행 0, `FAILED` 행 0, 최종 상태 `checkout_payment_process` `DONE` 6, `refund_payment_preparation` `DONE` 4, `refund_payment_process` `DONE` 4
- hang은 연결을 거절하지 않고 응답을 멈춘다: 앱은 연결 pool을 유지한 채 SQL 응답을 기다리고, Hikari는 새 연결로 늘리지 못한 채 대기 요청을 500 ms 만에 503으로 배출
- Hikari와 풀 관찰(앱 scrape이 단절 구간에 응답하지 않아 표본 수집 0건, 아래 로그와 Grafana 패널 값)

| 관찰 | 값 | 출처 |
|---|---|---|
| 앱 Prometheus scrape `up` | 두 단절 구간 0(약 20초씩 끊김) | `dbpartition-hikari-up.png` |
| Hikari `active` 최대 | 1 | `dbpartition-hikari-up.png` |
| Hikari `pending` 최대 | 12 | `dbpartition-hikari-up.png` |
| Hikari 로그 `total=1, active=1, idle=0, waiting=...` | waiting 7~9, timeout 504~505 ms | `app-log-digest.txt` |
| `Connection is not available` WARN | 176줄 | 앱 로그 WARN, ERROR 집계 |
| `CannotGetJdbcConnectionException` WARN과 ERROR | 117줄 | 앱 로그 WARN, ERROR 집계 |
| 끊긴 연결 표시 | SQLSTATE 08003, 08006 `PgConnection ... marked as broken` | `app-log-digest.txt` |
| capture/환불 결과 반영 대기 시간 | capture 48.8~49.8초, 환불 약 47초 | 이벤트 시각과 orders JSON |

- 단절 중 요청은 503으로 끝나지만 PayPal capture는 이미 완료된 뒤이므로, 해제 뒤 복구 worker가 capture 결과를 반영하고 process `attempts`는 1 유지, same-key 환불 재전송은 새 Sandbox 환불 없이 200 반환

## 결과: SIGTERM 정상 종료

실행 `sigterm1`, 측정 시작 load1 7.52, run 중 최대 11.04(clean window). 검증 9/9 통과

| 항목 | capture wave | 환불 wave |
|---|---|---|
| 요청 수 | 3 | 4 |
| claim 트리거 확인 | 3건, 231 ms | 4건, 270 ms |
| SIGTERM 뒤 프로세스 종료 | 4,265 ms, graceful true | 2,763 ms, graceful true |
| SIGTERM부터 재기동 healthy까지 | 9,846 ms | 8,912 ms |
| API 응답 | HTTP 200 3건 | HTTP 200 4건(1.88~2.45초) |
| 수렴(요청 전송 기준) | 10.2, 10.3, 10.4초 | p50 9.39초, 최대 9.61초 |
| 같은 key 재전송 | 0건 | 0건 |
| process `attempts` | 1 | 1 |
| graceful shutdown 로그 | `Commencing graceful shutdown` 2줄, `Graceful shutdown complete` 2줄 | 같은 로그(두 종료 합산) |
| Hikari 연결 실패 로그 | 0줄 | 0줄 |

- 결과: 대조 wave 주문 3건 수렴, Sandbox capture 6건 전부 정확히 1건, 환불 4건(`COMPLETED/DONE/COMPLETED`), DB 중복 4종 0, 종료 뒤 `PENDING` 0, `FAILED` 0
- SIGTERM을 받은 앱은 in-flight capture와 환불 HTTP 요청을 정상 완료(200)한 뒤 종료, 부분 상태나 capture, 환불 재시도 0건

## 결과: 3 broker Kafka에서 broker 하나 stop 20초

실행 `kafka3`, host load1 시작 9.83, run 중 최대 17.99(시작 기준 8 초과, 시간 값 맥락용). 검증 15/15 통과

### 주문과 환불

| 항목 | 값 |
|---|---|
| 주문 20건 | 전부 `PAID`, 오류 0, 승인 재시도 0, 108.6초 |
| 결제 제출(실제 PayPal 주문 생성 포함) p50/p95/최대 | 1,226 / 3,279 / 3,482 ms |
| 구매자 승인(headless Chromium) p50/p95/최대 | 7,993 / 13,788 / 14,226 ms |
| 승인 return(실제 PayPal capture 포함) p50/p95/최대 | 4,410 / 4,890 / 4,932 ms |
| capture 응답 뒤 `PAID`와 process `DONE` p50/p95 | 85 / 287 ms |
| 환불 대조 wave 5건 API | HTTP 200 5건, p50 112 ms(최대 255 ms) |
| 환불 대조 wave 수렴(두 outbox `DONE`) | p50 6.07초, 최대 7.17초 |
| 환불 장애 wave 5건 API | HTTP 200 5건, p50 139 ms(최대 140 ms) |
| 환불 장애 wave 수렴(두 outbox `DONE`) | p50 25.62초, 최대 25.62초 |
| 같은 수렴(broker start 명령 뒤) | 4.72~4.92초 |
| 장애 wave 재시도 | 0건(재시도 없이 수렴 5건) |
| Sandbox capture 객체 | 주문 20건 전부 정확히 1건 |
| Sandbox 환불 객체 | 10건(주문당 1건), 주문당 2건 이상 0 |

- broker stop 트리거: claim 확인 271 ms, claim 1건 관찰, 정지 시점 outbox 상태는 환불 command outbox `PUBLISHED` 5행, `PENDING` 0, `DONE` 0, 결과 event outbox 0행, 완료된 환불 0건
- 정지 시간 20,375 ms, start 뒤 under-replicated partition 0까지 4,442 ms
- backlog 표본 최대: `checkout_payment_process` `PENDING` 1행, `refund_payment_outbox` 5행, `payment_refund_result_outbox` 1행, 나머지 0
- DB 중복 4종 0, 종료 뒤 `PENDING`, `FAILED` 0

### 이벤트 전달과 유실 확인

| 항목 | 환불 command(`atlas.refund.events`) | 환불 결과(`atlas.payment.events`) |
|---|---|---|
| topic 끝 offset 합(환불 시작 전 → 끝) | 0 → 10 | 0 → 10 |
| DLQ topic offset 합 | 0 | 0 |
| consumer group lag(partition 할당 3) | 0 | 0 |
| topic record 수 | 10 | 10 |
| distinct event-id 수 | 10 | 10 |
| 같은 event-id 중복 record 수 | 0 | 0 |
| `event_inbox` `DONE` 행 수와 최대 attempts | 10, 1 | 10, 1 |
| outbox 상태별 행 수 | `refund_payment_outbox` `DONE` 10 | `payment_refund_result_outbox` `DONE` 10 |
| outbox `attempts` 최대와 2 이상 행 수 | 1, 0 | 1, 0 |
| shadow 대사 finding `REFUND_RESULT_EVENT_NOT_DELIVERED`, `REFUND_RESULT_OUTBOX_ORDER_MISMATCH` OPEN | 0 | 0 |
| 직접 SQL 결과 불일치 행 | 0 | 대상 외 |
| scanner 실행 횟수(prometheus) | 34 | 34 |

- 발행된 event-id와 소비된 event-id가 환불 10건, 결과 10건으로 같고 topic record와 distinct event-id가 각각 10으로 같아 이 run에서 이벤트 유실과 중복 발행 0건
- [EXP-234](EXP-234-kafka-order-path-saturation.md)의 단일 broker pause run에서 관찰된 payment topic 중복 발행(record 11, distinct event-id 10)은 이 run에서는 0건, 단일 run 관찰이며 재현 조건 차이(broker stop과 replication 3)로 원인을 일반화 0건
- 앱 로그의 Kafka 관련 WARN, ERROR 줄 수 3(내용은 남기지 않음), 종료 시점 consumer group lag 0과 대사 finding 0

## GUI와 프로파일

- Grafana 12.1.1 + 공식 image renderer, 대시보드 [`paypal-real-load.json`](../../load-tests/paypal-real-load/grafana/dashboards/paypal-real-load.json) 7개 패널, Docker 기반 캡처만 사용
- 캡처 파일(작업 폴더의 exp237 결과 폴더, 저장소에 올리지 않음)
  - `dbpartition`: `dbpartition-hikari-up.png`, `dbpartition-done.png`, `dbpartition-final-state.png`, `dbpartition-pending.png`, `dbpartition-http-max.png`, `dbpartition-app-gauges.png`, `dbpartition-failed.png`
  - `sigterm`: `sigterm-hikari-up.png`, `sigterm-done.png`, `sigterm-final-state.png`, `sigterm-pending.png`, `sigterm-http-max.png`, `sigterm-app-gauges.png`, `sigterm-failed.png`
  - `kafka`: `kafka-done.png`, `kafka-pending.png`, `kafka-final-state.png`, `kafka-hikari-up.png`, `kafka-http-max.png`, `kafka-app-gauges.png`, `kafka-failed.png`
- 읽는 법: `dbpartition-hikari-up.png`는 두 단절 구간에서 `active` 최대 1과 `pending` 최대 12, 앱 scrape `up`이 0으로 끊긴 모양, `sigterm-done.png`는 capture와 환불 process와 outbox `DONE`이 재기동 뒤 계단으로 오르는 모양, `kafka-done.png`는 broker stop 20초 구간에서 `refund_payment_outbox` `DONE`이 멈췄다가 5건이 이어서 오르고, `kafka-final-state.png`는 `checkout_payment_process` 20행, 환불 준비, process, 두 outbox 각 10행이 `DONE`
- 캡처 sha256: `dbpartition-hikari-up.png` `a84e5c60b457c185a14f9ff46c0af2be629f1ab50d02763d6e1bac0f0d4ed952`, `dbpartition-final-state.png` `7c125e583bfb1a3aae0dbb6b3c4bd96c35871531ca77412f9690d8594ab5129d`, `sigterm-final-state.png` `7c125e583bfb1a3aae0dbb6b3c4bd96c35871531ca77412f9690d8594ab5129d`, `sigterm-done.png` `f5bdb22e4e1fd76b08a92990f81183221cf2f555c29144feff102f4a56b77692`, `kafka-done.png` `4141400017744030745a3c7abf67604861a3656dce3b8d9dfc6518e00deaa7dd`, `kafka-final-state.png` `38862470866b26e335f7afc6075ddcfdda553fca7f862357907f1c1c2fff0f3e`, `kafka-pending.png` `e3c257523e2b9f18b855c0a55f2a2274569096bf84cb90ad7986d5df8145551e`

## 해석

- 질문 1: 앱 DB를 hang으로 20초 끊은 `dbpartition1`에서 capture 3건과 환불 4건은 첫 요청이 503으로 실패했지만 같은 key 재전송과 복구 worker로 수렴하고 Sandbox와 DB 중복 0, H1은 관찰 범위에서 성립
- `docker pause`([EXP-233](EXP-233-real-paypal-load-and-fault.md))와 hang의 차이: pause는 DB 프로세스 정지 상태라 해제 뒤 기존 연결 유지, hang은 proxy가 요청을 전달하지 않아 새 연결도 handshake 정지, Hikari `total=1, active=1` 고정과 대기 요청 500 ms 뒤 503 배출, 단절 구간 앱 scrape 0
- 질문 2: 진행 중 capture와 환불 요청에 SIGTERM을 보낸 `sigterm1`에서 앱은 in-flight 요청을 HTTP 200으로 완료한 뒤 2.8~4.3초에 정상 종료하고 8.9~9.8초에 재기동 healthy, 부분 상태와 중복 0, H2는 관찰 범위에서 성립
- 질문 3: broker 3개 중 하나를 20초 stop한 `kafka3`에서 장애 wave 환불 5건이 재시도 없이 25.6초에 수렴하고 outbox 10행, DLQ 0, lag 0, event-id 유실과 중복 0, H3는 관찰 범위에서 성립
- 장애 wave 환불 수렴이 25.6초인 이유는 broker stop 20초와 start 뒤 under-replicated 0까지 4.4초, relay, consumer poll 주기가 더해진 값과 같은 규모이며 용량이나 성능 개선 주장 0건
- 앱 코드 변경 0건, 설정 변경 0건, Kafka 경로는 환불 outbox 두 종류만 관찰, 주문 단위 결제와 read model 경로는 이 실험 범위 밖

## 한계

- 단일 호스트, 단일 앱 인스턴스, 시나리오별 run 1회, 통계적 유의성 주장 0건
- 호스트 오염: `sigterm1`만 시작 load1 7.52와 최대 11.04로 clean window 기준을 충족, `dbpartition1`은 시작 6.71와 최대 27.42, `kafka3`는 시작 9.83와 최대 17.99로 오염 구간을 포함, 따라서 두 run의 시간 값은 맥락용이고 중복 0, 수렴, 유실 0 같은 불변식만 근거
- `dbpartition1`의 Hikari 표본 수집은 단절 구간 앱 scrape이 응답하지 않아 표본 0건, 풀 상태 값은 Grafana 패널과 앱 로그의 `total`, `active`, `waiting` 줄에서 취한 값
- 장애 지점은 provider 호출 claim 직후 1곳씩, 다른 crash 지점(claim 이전, 결과 저장 직전 등)은 [EXP-186](EXP-186-saga-crash-point-enumeration.md)과 통합 시험 소관
- SIGTERM은 graceful 제한 30초 안에 끝나는 경우만 관찰, 30초를 넘겨 SIGKILL로 이어지는 경우와 재배포 도중 SIGTERM은 이 실험 범위 밖
- Kafka 3 broker는 broker 하나(`kafka2`)만 20초 stop한 경우만 관찰, broker 2개 정지, controller 정지, broker 간 네트워크 단절, `min.insync.replicas=2` 미달 상황은 이 실험 범위 밖
- `kafka3`의 중복 event-id 0건은 단일 run 관찰, [EXP-234](EXP-234-kafka-order-path-saturation.md)의 pause run에서 관찰된 중복 발행 1건의 재현 조건과 차이를 분리한 시험은 0건
- `kafka3`의 이벤트 유실 비교는 이 run에서 만든 환불 10건과 결과 event 10건 범위, 다른 topic과 다른 phase의 이벤트는 대상 외
- GUI 캡처는 대시보드 7개 패널 정적 이미지, 다른 Grafana 대시보드와 Jaeger, Loki 캡처는 0건
- FX는 합성 스냅샷, Sandbox 구매자 계정 1개를 모든 승인에 사용, Kafka와 무관한 주문 단위 결제(`orderpay`)와 포화(`saturation`)는 재실행 0건
- 앱 로그와 topic 덤프에서 Kafka WARN 3줄의 내용은 기록 0건(원인 분류 0건)

## 재현

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@25 DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_RYUK_DISABLED=true
# 앱 DB 네트워크 단절(hang 20초, toxiproxy)
REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 SKIP_BUILD=1 PHASES=dbpartition DB_PARTITION_SECONDS=20 bash load-tests/paypal-real-load/run-local.sh
# capture와 환불 진행 중 SIGTERM 정상 종료와 재기동
REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 SKIP_BUILD=1 PHASES=sigterm bash load-tests/paypal-real-load/run-local.sh
# 3 broker Kafka에서 broker 하나 stop 20초(주문 20건, 환불 10건)
REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 SKIP_BUILD=1 KAFKA=1 KAFKA_BROKERS=3 PHASES=kafka KAFKA_ORDERS=20 KAFKA_REFUNDS=10 KAFKA_PAUSE_SECONDS=20 CONCURRENCY=3 bash load-tests/paypal-real-load/run-local.sh
```

- 필요: git 제외 `.env.local`의 Sandbox 자격 증명과 구매자 계정, Docker, JDK 25, node, `measure-lock.sh`(스크립트가 잡고 풂)
- 결과 위치: `RESULTS_DIR`, 원자료(`summary.json`, 주문별 JSON, backlog 표본, Grafana PNG)의 저장소 업로드 0건
- 이 문서의 표가 숫자의 정본, 원자료 삭제 시 위 명령과 `load-flow.mjs`로 재생성

## 결론

- 앱 DB의 네트워크 hang 20초에서 capture와 환불이 같은 key 재전송과 복구 worker로 중복 없이 수렴하고 Hikari 풀 대기와 503 배출 동작을 관찰
- capture와 환불 진행 중 SIGTERM에서 앱이 in-flight 요청을 HTTP 200으로 마치고 2.8~4.3초에 정상 종료, 재기동 뒤 중복과 정체 행 0
- Kafka KRaft broker 3개, 복제 계수 3, `min.insync.replicas=2` 구성에서 broker 하나를 20초 stop해도 환불 10건이 outbox와 결과 event 유실, 중복 0으로 수렴
- 성능 개선 주장 0건, 최대 처리량 주장 0건, broker 2개 정지와 graceful 30초 초과 종료는 실행 0건

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| 앱 DB hang 20초 중 capture 3건과 환불 4건이 503 뒤 같은 key 재전송과 복구 worker로 수렴, Sandbox와 DB 중복 0, 정체, FAILED 행 0 | `dbpartition1` 검증 9건, Sandbox 직접 조회 | 측정 1회(호스트 오염 run, 불변식만 근거) |
| 앱 DB hang은 연결을 거절하지 않고 pool을 대기시키며 요청을 500 ms 내 503으로 배출, 앱 scrape 중단 | `dbpartition-hikari-up.png`, 앱 로그 `total=1, active=1, waiting=7~9`, WARN 176줄, `CannotGetJdbcConnectionException` 117줄 | 측정 1회, 표본 수집 0건으로 Grafana와 로그 값 |
| capture와 환불 진행 중 SIGTERM에 in-flight 요청을 HTTP 200으로 완료하고 2.8~4.3초에 정상 종료, 8.9~9.8초에 재기동 healthy, 중복, 정체 행 0 | `sigterm1` 검증 9건, graceful 로그 2회, 종료 시간 기록 | 측정 1회(clean window) |
| Kafka broker 3개 중 하나를 20초 stop해도 환불 장애 wave 5건이 재시도 없이 25.6초에 수렴, outbox 10행 `DONE`, DLQ 0, lag 0 | `kafka3` 검증 15건, topic offset과 event-id 덤프, `event_inbox` | 측정 1회(호스트 오염 run, 불변식만 근거) |
| Kafka 3 broker에서 발행 event-id와 소비 event-id 일치(환불 10건, 결과 10건), 중복 발행 0, 대사 finding 0 | `kafka3` topic dump(distinct 10/10, duplicate 0), inbox DONE 10/10, scanner 34회 | 측정 1회 |
| 성능 개선과 용량 | 미해당 | 주장 0건 |

## 검증 상태

- 실행한 시험: `dbpartition1` 9/9, `sigterm1` 9/9, `kafka3` 15/15, 전부 실제 PayPal Sandbox, 앱 코드와 설정 변경 0건
- 시간 값의 신뢰: clean window는 `sigterm1`(load1 7.52~11.04), `dbpartition1`(6.71~27.42)과 `kafka3`(9.83~17.99)은 오염 구간 포함, 불변식과 건수만 근거
- 범위 밖: broker 2개 정지와 controller 정지, `min.insync.replicas` 미달, SIGTERM 30초 초과 강제 종료, 재배포 도중 SIGTERM, 주문 단위 결제, 포화 재실행은 실행 0건
- 원자료: 작업 폴더에만 보관(`summary.json`, 주문별 JSON, backlog 표본, 앱 로그 다이제스트, Grafana PNG), 이 문서의 표가 정본
- 문서 검사: `python3 ~/.agents/skills/korean-noun-style/scripts/check.py`와 `check_structure.py` 통과
