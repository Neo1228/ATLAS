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
| 3 | 환불 준비 분리 | `ATLAS_REFUND_PREPARATION_ENABLED`(false), worker flag | flag false |
| 4 | checkout, order, refund process manager | `ATLAS_CHECKOUT_PAYMENT_PROCESS_ENABLED` 등(yml 기본 true, 시험 기본 false) | flag false, 위 gate 결과로 cutover 보류 |
| 5 | SKU 재고 pool outbox | `ATLAS_CATALOG_INVENTORY_POOL_OUTBOX_ENABLED`(false), worker flag | flag false 뒤 미처리 outbox 행의 worker 처리 완료 확인 |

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
| DB 장애, rebalance | 미실행 | 실제 stack 실행과 GUI 증거 필요 |
| rollback 중 재시작 | 미실행 | 실제 stack 실행 필요 |

## cutover gate 실행 결과

- 방법: 변경 0건 코드에서 `ATLAS_CHECKOUT_PAYMENT_PROCESS_ENABLED`, `ATLAS_ORDER_PAYMENT_PROCESS_ENABLED`, `ATLAS_REFUND_PAYMENT_PROCESS_ENABLED`를 true로 두고 통합 시험 실행
  - 테스트 `application.yml`이 main 설정을 가리므로 시험의 기본 경로는 flag false(기존 동기 경로)
  - old path 삭제 실험은 같은 실패 집합을 낸 뒤 폐기, 삭제 변경 0건 반영
- 결과: 5개 시험 클래스 72건 중 16건 실패, 전체 suite 1,175건 중 삭제 실험 기준 37건 실패

| 시험 | 실패 | 해석 |
|---|---|---|
| `SagaCrashLocalInventoryIntegrationTest` | 12건 | crash 지점 뒤 `V1_WORKERS_ONLY`에서 `paid=false but captured=true`, checkout 미종결, 장부 journal 0건 |
| `SagaCrashRemoteLocationIntegrationTest` | 19건(전체 suite 실행 기준) | 같은 유형의 미수렴 crash 지점 |
| `ConcurrentRefundMoneyInvariantIntegrationTest` | 1건 | 32 racer 중 주문을 닫는 요청이 1건이어야 하나 7건 |
| `CheckoutBuyerHoldLimitIntegrationTest` | 1건 | 취소 반복 한도가 기존 경로와 다르게 적용 |
| `BuyerFlowIntegrationTest` | 1건 | fulfillment 삽입 실패 시 기존은 5xx 후 재조정, process는 200 응답 |
| `SettlementLedgerIntegrationTest` | 1건 | 둘째 ledger entry 실패 시 기존의 전체 rollback 계약과 다름 |

- 판정: shadow와 invariant 위반 1건 이상, 조건표에 따라 cutover 중지와 old path 유지
- 후속: 각 실패의 원인 확정, 수정, 같은 시험 재통과 뒤 flag 기본값과 old path 삭제 재검토

## 증거 상태

- 이 문서의 범위는 절차 정본, 경계별 cutover 실행 완료 주장 0건
- 미실행 항목(부하 비교, GUI 캡처, old path 삭제) 잔존 기간 #1364 완료 처리 금지
