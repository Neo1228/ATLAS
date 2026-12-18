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
| 1 | 환불 command outbox | `ATLAS_REFUND_OUTBOX_ENABLED`(false), relay와 consumer flag | flag false |
| 2 | 환불 결과 event | `ATLAS_REFUND_RESULT_EVENT_ASYNC_DELIVERY`(false) | flag false |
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
| 실제 stack에서 flag false legacy 경로(`b2525611`) | 실행 0건 | 이전 release 기본값(process manager 경로)만 관찰, flag false 경로는 별도 실행 필요 |
| 환불 결과 event outbox와 환불 command outbox(Kafka) | 실행 0건 | 기본값에서 꺼진 채 행 0건만 관찰, Kafka를 켠 실제 stack 실행 필요 |
| 주문 단위 결제 경로의 `order_payment_process` | 실행 0건 | checkout 경로는 행 0건, 주문 단위 결제 경로의 실제 Sandbox 시험 필요 |
| rollback 또는 재배포 도중 재시작 | 실행 0건 | 실제 stack 실행 필요 |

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
- 실행 0건 항목(flag false 경로, Kafka 경로, 주문 단위 결제 경로, 재배포 도중 재시작) 잔존 기간 #1364 완료 처리 금지
