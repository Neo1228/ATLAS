# EDA 전환 cutover와 rollback runbook

- 상태: 절차 확정, 경계별 실행 증거는 아래 증거 상태 표에 기록
- 날짜: 2026-12-17
- 관련: [#1364](https://github.com/Neo1228/ATLAS/issues/1364), [ADR-0217](adr/ADR-0217-eda-cutover-and-rollback-procedure.md), [EDA 이벤트 계약 목록](eda-event-contracts.md), [P1 shadow 대사](eda-p1-shadow-reconciliation.md)

## 원칙

- 경계마다 flag 하나로 전환, flag false가 rollback 경로
- 전환 전 대사 통과, 전환 뒤 대사 재통과, 어느 한 단계 실패 시 해당 경계만 rollback
- old path 삭제 시점: rollback 실행 증거 확보 뒤

## 경계별 flag와 순서

| 순서 | 경계 | flag(기본값) | rollback |
|---|---|---|---|
| 1 | 환불 command outbox | `ATLAS_REFUND_OUTBOX_ENABLED`(true), relay와 consumer flag(기본 true), 기본 경로 | flag false로 동기 경로 전환 |
| 2 | 환불 결과 event | `ATLAS_REFUND_RESULT_EVENT_ASYNC_DELIVERY`(true), 기본 경로 | flag false로 동기 reconcile 전환 |
| 3 | 환불 준비 분리 | 삭제된 `ATLAS_REFUND_PREPARATION_ENABLED`, `ATLAS_REFUND_PREPARATION_WORKER_ENABLED`, 기본 경로 | 이전 release로 되돌림, [ADR-0213](adr/ADR-0213-refund-preparation-transaction-split.md) |
| 4 | checkout, order, refund process manager | 삭제된 `ATLAS_CHECKOUT_PAYMENT_PROCESS_ENABLED` 등 3종, 기본 경로 | 이전 release로 되돌림, [ADR-0218](adr/ADR-0218-process-manager-cutover-gate-result.md) |
| 5 | SKU 재고 pool outbox | 삭제된 `ATLAS_CATALOG_INVENTORY_POOL_OUTBOX_ENABLED`와 worker flag, 기본 경로 | 이전 release 배포, 미처리 outbox 행은 worker가 소진 |

## 경계마다 반복하는 절차

1. 사전 확인
   - shadow 대사 finding `OPEN` 0건(`REFUND_RESULT_EVENT_NOT_DELIVERED`, `REFUND_RESULT_OUTBOX_ORDER_MISMATCH` 포함)
   - DLQ 정상 이벤트 0건, consumer lag와 oldest age가 사전 기준 이내
2. worker와 relay 먼저 기동, 그다음 발행 측 flag 활성
3. 전환 뒤 확인
   - outbox `PENDING` 건수와 oldest age 정상 범위
   - capture와 refund 중복 0건, 재고 pool 누락 0건
4. rollback
   - 발행 측 flag를 false로 되돌림, worker는 남은 outbox를 소진할 때까지 유지
   - 소진 뒤 worker 중지, 대사 재실행

## data migration

| 단계 | 내용 |
|---|---|
| backfill | 신규 table은 migration에서 빈 상태로 생성, 과거 행 이관 0건 |
| freeze | 발행 측 flag 전환 순간에도 동기 경로의 기존 행은 그대로 처리, 동시 쓰기 금지 기간 0건 |
| 복구 | outbox 행은 멱등 키로 재처리, 중복 전달은 inbox 또는 멱등 계약으로 흡수 |

## 장애 matrix 실행 상태

| 장애 | 실행 증거 | 상태 |
|---|---|---|
| provider timeout과 UNKNOWN | 기존 통합 시험, [ADR-0030](adr/ADR-0030-paypal-currency-boundary.md) | 단위와 통합 시험 수준 |
| 중복, 역전 이벤트 | `ProductChangeEventConsumerIntegrationTest` | 통합 시험 통과 |
| read model 유실 복구 | `ProductSearchReindexIntegrationTest` | 통합 시험 통과 |
| broker pause와 consumer 중지, 재시작 | `ProductChangeEventConsumerFaultIntegrationTest` | 통합 시험 통과, 복구 뒤 유실과 중복 반영 0건 |
| worker crash와 lease 만료 | `ProductInventoryPoolOutboxCrashIntegrationTest` | 통합 시험 통과, 후속 worker 인수와 중복 완료 0건 |
| DB pause, consumer rebalance | `ProductChangeEventConsumerDbFaultIntegrationTest` | 통합 시험 통과, 복구 뒤 수렴과 중복 행 0건 |
| 실제 PayPal Sandbox 부하(주문 40건, 환불 13건)와 GUI, JFR | [EXP-233](../03-experiments/EXP-233-real-paypal-load-and-fault.md) `load2` | 관찰, Sandbox capture와 환불 중복 0, process와 outbox 정체 행 0, Grafana 7종과 flamegraph 캡처 |
| 실제 stack DB pause 15초 중 capture와 환불 | EXP-233 `dbpause2`~`dbpause4` | 관찰, 세 run 모두 중복 0과 수렴, 요청은 pause 중 503, unpause 뒤 34~59초에 수렴, 시간 값은 호스트 오염 run이라 맥락용 |
| 실제 stack 앱 JVM kill -9 중 capture와 환불 | EXP-233 `crash1` | 관찰, 중복 0과 수렴, 재기동 healthy 뒤 45~66초에 수렴 |
| 이전 release(`b2525611`) 재배포 | EXP-233 `old-fresh`, `redeploy2` | 관찰, 새 DB와 cutover 뒤 DB 모두 기동, 주문과 환불 수렴, Flyway는 앞선 version 87을 경고만 남기고 수용 |
| 실제 stack에서 flag false 단일 transaction 경로(`b2525611`, checkout, refund 경로) | [EXP-234](../03-experiments/EXP-234-kafka-order-path-saturation.md) `flagoff1` | 관찰, 세 flag false, 새 DB, 주문 4건과 환불 2건 수렴, 세 process 표 0행, Sandbox 중복 0, 새 DB 밖의 DB 상태 호환성은 실행 0건 |
| 주문 단위 결제(campaign ticket) flag false 경로 | [EXP-238](../03-experiments/EXP-238-campaign-flagoff-and-dup-event.md) `flagoff-campaign1` | 관찰, `b2525611` jar와 세 flag false, 새 DB, campaign 주문 6건과 환불 2건 수렴, 세 process 표 0행, Sandbox capture와 환불 중복 0, 검증 9/9 통과(호스트 load1 오염 구간이라 시간 값은 맥락용) |
| 환불 command outbox와 환불 결과 event outbox(Kafka 단일 broker) | EXP-234 `kafka1`, `kafka2`, [EXP-238](../03-experiments/EXP-238-campaign-flagoff-and-dup-event.md) | 관찰, 환불 10건 Sandbox 중복 0, 두 outbox 10행 `DONE`, DLQ 0, consumer lag 0, 대사 finding 0, payment topic 중복 발행 1건을 consumer inbox가 흡수. 중복 원인은 이미 idempotent producer에서 전송 시한 만료 뒤 relay 재발행(at-least-once), 재현 시험 통과 |
| Kafka broker `docker pause` 15초 중 환불(provider 호출 claim 직후) | EXP-234 `kafka1`, `kafka2` | 관찰, 장애 wave 환불 5건씩 재시도 없이 수렴, 수렴은 unpause 뒤 0.3~9.6초, 중복 환불 0. broker kill, 네트워크 단절, consumer 중지는 실행 0건, 다중 broker는 EXP-237 `kafka3` 참고 |
| 주문 단위 결제 경로의 `order_payment_process`(campaign ticket 주문) | EXP-234 `orderpay1` | 관찰, 주문 6건 capture 중복 0, process 6행 `DONE`, 주문 기준 환불 2건 수렴, [EXP-240](../03-experiments/EXP-240-default-event-path-and-last-faults.md) `orderpay-control`에서 취소와 만료 수렴, capture와 refund 0건 |
| 결제 제출 포화(worker 3~24, 단계 20초) | EXP-234 `saturation1`~`saturation4`, [EXP-238](../03-experiments/EXP-238-campaign-flagoff-and-dup-event.md) | 관찰, 기본 설정은 worker 4까지 오류 0이고 6에서 `LOAD_SHED` 503 시작, 거절을 끈 구성은 24 worker까지 429와 5xx 0, 처리량은 앱 단독 용량 아님. 원인은 CRITICAL 상한 8과 0.5초 latency target이 약 1.1초 Sandbox create-order보다 짧은 것, 설정 변경 0건 |
| 검색 read model의 별도 JVM과 PostgreSQL 정지와 시작 | [EXP-235](../03-experiments/EXP-235-readmodel-separation-and-network-partition.md) | 관찰, 쓰기 흐름 도중 `kill -9`와 DB 정지 뒤 유실 0과 중복 0 수렴, 정지 동안 원본 쓰기 555건과 실제 checkout 성공, 시간 값은 호스트 오염 구간 포함이라 맥락용 |
| 정산 조회 투영의 별도 JVM과 PostgreSQL 정지와 시작 | EXP-235 | 관찰, 원장 항목 8,508개와 판매자 24명 잔액 일치, `drift` 0, 트리거 `DISABLE` 뒤 이벤트와 투영 불변, [EXP-240](../03-experiments/EXP-240-default-event-path-and-last-faults.md) `v41-rollback`에서 V41 rollback SQL exit 0, 투영 불변, 같은 jar 재기동은 Flyway `outOfOrder` 오류 |
| location B 네트워크 단절(hang, 거절, 응답 지연) 중 취소와 승인 뒤 claim과 환불 | EXP-235 | 관찰, 단절 동안 종결 0건과 `attempts=0`, 해제 뒤 수렴, PayPal capture와 환불 1건, hang과 거절은 응답 시간만 다름 |
| 앱 PostgreSQL 네트워크 hang 20초 중 capture와 환불 | [EXP-237](../03-experiments/EXP-237-db-partition-sigterm-kafka.md) `dbpartition1` | 관찰, Hikari 대기와 503 뒤 같은 key 재전송과 복구 worker로 수렴, Sandbox capture와 환불 중복 0, process와 outbox 정체 행 0, Hikari pending 최대 12, 시간 값은 호스트 오염 run이라 맥락용 |
| capture와 환불 진행 중 앱 JVM SIGTERM 정상 종료와 재기동 | EXP-237 `sigterm1` | 관찰, in-flight 요청 HTTP 200 완료 뒤 2.8~4.3초 정상 종료, 8.9~9.8초 재기동 healthy, 중복과 정체 행 0 |
| Kafka 3 broker 중 non-controller broker 1대 네트워크 격리 20초 중 환불 | [EXP-246](../03-experiments/EXP-246-kafka-network-isolation.md) `20261219-150437` | 관찰, reconnect 20,212 ms와 ISR 복귀 10,979 ms, 장애 환불 2건 재시도 없이 수렴, outbox 8행 `DONE`, DLQ 0, lag 0, event-id 중복 0, 검증 15/15 |
| Kafka 3 broker 활성 controller broker `kill -9` 뒤 20초 후 start 중 환불 | [EXP-245](../03-experiments/EXP-245-kafka-controller-and-two-broker-kill.md) `20261219-142633` | 관찰, 장애 환불 2건 재시도 없이 수렴, outbox 8행 `DONE`, DLQ 0, lag 0, payment topic event-id 중복 record 1건을 inbox가 흡수, 검증 15/15 |
| Kafka 3 broker 2대 `kill -9` 뒤 20초 후 start 중 환불 | EXP-245 `20261219-142935` | 관찰, controller 1대 생존, ISR 1,587 ms 복귀, 장애 환불 2건 재시도 없이 수렴, outbox 8행 `DONE`, DLQ 0, lag 0, event-id 중복 0, 검증 15/15 |
| Kafka 3 broker(복제 계수 3, `min.insync.replicas=2`)에서 broker 하나 `kill -9` 뒤 20초 후 start 중 환불 | [EXP-244](../03-experiments/EXP-244-kafka-kill-and-million-rows.md) `kafka-kill1` | 관찰, 장애 wave 환불 2건 재시도 없이 수렴, outbox 8행 `DONE`, DLQ 0, lag 0, event-id 중복 0, 검증 15/15 |
| Kafka 3 broker(복제 계수 3, `min.insync.replicas=2`)에서 broker 하나 stop 20초 중 환불 | EXP-237 `kafka3` | 관찰, 장애 wave 환불 5건 재시도 없이 수렴, outbox 10행 `DONE`, DLQ 0, lag 0, event-id 유실과 중복 0, broker 2개 정지와 controller 정지는 실행 0건 |
| flag 끔 rollback | N/A | [ADR-0218](adr/ADR-0218-process-manager-cutover-gate-result.md)로 flag 삭제, rollback은 이전 release 재배포(위 `redeploy2` 관찰) |
| 검색 read model flag false rollback | [EXP-239](../03-experiments/EXP-239-redeploy-kill-and-readmodel-rollback.md) `readmodel-rollback1` | 관찰, role JVM과 전용 DB 정지, 같은 jar와 flag false 재기동, 원본 `GET /api/products/search` 200으로 상품 12건 일치, read model 경로 404, 상품 쓰기와 outbox 발행 정상, 트리거 상태 불변 |
| rollback 또는 재배포 도중 재시작 | [EXP-239](../03-experiments/EXP-239-redeploy-kill-and-readmodel-rollback.md) `redeploy-kill1` | 관찰, 이전 release(`b2525611`) jar 기동 1,573 ms에 kill -9 뒤 재기동, Flyway는 version 87을 경고만 남기고 수용, 주문 2건과 환불 1건 수렴, Sandbox와 DB 중복 0, 정체와 FAILED 행 0 |
| V41 rollback 뒤 같은 jar와 이전 release jar 재기동 | [EXP-241](../03-experiments/EXP-241-flyway-rollback-reapply.md), [EXP-242](../03-experiments/EXP-242-rollback-data-oldjar-and-natural-expiry.md) | 관찰, 6개 rollback 스크립트 재적용 시험 통과, 시드 행 보존, 이전 release `b2525611`이 V41 재적용 뒤 주문과 환불 수렴 9/9, 자연 만료 수렴 11/11 |

## cutover gate 실행 결과

- 1차 실행: 변경 0건 코드에서 세 flag를 true로 두고 통합 시험 실행
  - 테스트 `application.yml`이 main 설정을 가려 시험의 기본 경로가 기존 동기 경로
  - 5개 시험 클래스 72건 중 16건 실패, old path를 삭제한 실험에서는 전체 1,175건 중 37건 실패
- 원인 분류

| 시험 | 1차 실패 | 원인 | 조치 |
|---|---|---|---|
| `SagaCrashLocalInventoryIntegrationTest`, `SagaCrashRemoteLocationIntegrationTest` | 31건 | crash 시험 harness가 process manager의 `resumePending`을 worker로 돌리지 않고 lease와 `next_attempt_at` 되감기 0건 | harness에 세 process worker 추가, lease와 backoff 되감기 추가, 결함이 아닌 시험 공백 |
| `CheckoutBuyerHoldLimitIntegrationTest` | 1건 | 시험이 시각을 옮기는 컬럼에 process 경로가 쓰는 `cancellation_requested_at`이 빠짐 | 시험의 시각 이동 대상에 컬럼 추가 |
| `ConcurrentRefundMoneyInvariantIntegrationTest` | 1건 | 요청별 최종 상태가 완료 시점의 주문 전체 환불 여부로 정해져 7건이 `FULLY_RECORDED`, 금액 불변식은 유지 | 기대를 정확히 1건에서 1건 이상으로 변경 |
| `BuyerFlowIntegrationTest`, `SettlementLedgerIntegrationTest` | 2건 | 단일 transaction 전체 rollback과 예외 전파 계약이 단계별 transaction과 재시도 계약으로 변경 | 시험을 단계별 계약으로 수정, 앞 단계 결과는 남고 실패 단계만 재시도 |

- 2차 실행: 위 조치 뒤 flag 3종과 old path 삭제, 전체 `./gradlew test` 1,519건 실패 0건, checkstyle 통과
- 한계: 부하 비교와 GUI 증거 미수행, 단계별 contract로 바뀐 두 시험의 의미 변화는 사용자 응답 계약 변경이므로 운영 영향 검토 대상

## 증거 상태

- 이 문서의 범위는 절차 정본, 경계별 cutover 실행 완료 주장 0건
- 실제 PayPal Sandbox 부하와 장애 관찰: [EXP-233](../03-experiments/EXP-233-real-paypal-load-and-fault.md), 위 장애 matrix 표의 관찰 행이 범위 전부
- 실제 PayPal Sandbox 부하와 Kafka 경로, 주문 단위 결제, flag false 경로 관찰: [EXP-234](../03-experiments/EXP-234-kafka-order-path-saturation.md), 위 장애 matrix 표의 관찰 행이 범위 전부
- 실행 0건 항목 0건, campaign 주문 취소와 만료는 만료 시각을 앞당긴 fixture와 자연 10분 대기 [EXP-242](../03-experiments/EXP-242-rollback-data-oldjar-and-natural-expiry.md) 모두 관찰, 정산 V41 rollback 뒤 같은 jar 재기동은 `spring.flyway.out-of-order=true` 기본 설정으로 V41 재적용([EXP-241](../03-experiments/EXP-241-flyway-rollback-reapply.md))
- 환불 Kafka 경로 flag 3종(`ATLAS_REFUND_OUTBOX_ENABLED`, `ATLAS_PAYMENT_OUTBOX_ENABLED`, `ATLAS_REFUND_RESULT_EVENT_ASYNC_DELIVERY`)은 기본 true로 전환, [EXP-240](../03-experiments/EXP-240-default-event-path-and-last-faults.md)에서 flag 지정 0건으로 관찰
- 실제 PayPal Sandbox 앱 DB hang, SIGTERM 정상 종료, 3 broker Kafka 관찰: [EXP-237](../03-experiments/EXP-237-db-partition-sigterm-kafka.md), 위 장애 matrix 표의 관찰 행이 범위 전부
