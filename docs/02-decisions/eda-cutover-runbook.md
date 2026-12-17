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
| 4 | checkout, order, refund process manager | `ATLAS_CHECKOUT_PAYMENT_PROCESS_ENABLED` 등(true) | flag false |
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

## 증거 상태

- 이 문서의 범위는 절차 정본, 경계별 cutover 실행 완료 주장 0건
- 미실행 항목(부하 비교, GUI 캡처, old path 삭제) 잔존 기간 #1364 완료 처리 금지
