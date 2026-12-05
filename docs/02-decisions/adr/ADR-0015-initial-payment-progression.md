# ADR-0015: 초기 payment operation 진행

> [!WARNING]
> 이 ADR은 초기 provider operation 저장 방식의 역사 기록. 현재 결제 흐름은 [ADR-0026 PayPal Sandbox](ADR-0026-paypal-sandbox-payments.md)와 [ADR-0029 recovery contract](ADR-0029-order-payment-recovery-contract.md) 기준

| 항목 | 내용 |
|---|---|
| 상태 | 대체 (D-081) |
| 결정 ID | D-070 |
| 결정일 | 2026-11-05 |
| 관련 요구사항 | [FR-010](../../01-requirements/requirements-index.md) |
| 추적 | [Issue #127](https://github.com/Neo1228/ATLAS/issues/127) |

## 배경

초기 payment flow의 provider operation 결과는 재시도와 order 후속 처리 실패 이후에도 복구 요건
같은 operation 재전달의 외부 결과와 내부 side effect 중복 금지. 따라서 operation state와 idempotency key 저장 방식 검토

## 초기 결정

- 당시 provider adapter는 PostgreSQL에 operation phase, `requestId`, 결과 상태 저장
- 같은 `(phase, requestId, idempotencyKey)` 재요청은 기존 결과 replay
- 다음 scripted result는 새 key 전용
- 외부 operation result 선저장
- Order/Inventory/Settlement/Fulfillment 변경은 별도 업무 transaction
- `reconcile`, `cancel`은 idempotent key로 보호. 입력 key 최대 길이 221자; 내부 suffix를 포함한 저장 컬럼은 `VARCHAR(255)`
- 별도 polling worker 미도입, 명시적 reconciliation 사용

## 근거와 결과

영속 operation state는 재시도 후 기존 결과 복원. 외부 operation 결과와 내부 업무 효과의 transaction 경계 분리
이 결정은 당시 provider adapter의 저장 방식만 설명하며 현재 PayPal provider contract와 무관

## 후속 결정

D-081에서 PayPal Sandbox authorization/capture/void/refund와 확인된 provider result 반영을 승인, 구현. Current idempotency, webhook, timeout/unknown-result recovery는 [ADR-0026](ADR-0026-paypal-sandbox-payments.md)과 [ADR-0029](ADR-0029-order-payment-recovery-contract.md) 참조

## 근거 보강

- **주장**: provider operation phase / `requestId` / 결과 상태를 PostgreSQL에 저장하고 `(phase, requestId, idempotencyKey)` 재요청은 기존 결과 replay, 외부 결과 선저장 후 Order/Inventory/Settlement/Fulfillment 변경은 별도 업무 transaction
- **측정 환경/표본**: 측정 0건; operation 저장량, 재시도 부하, replay 비율 기록 부재; 근거는 당시 PR #129/#131 구현 기록
- **가정/가설**: 같은 operation 재전달이 provider에서 동일 결과를 반환한다는 전제와 idempotency key 최대 221자 가정
- **공식/재계산**: 용량 공식 미해당; 저장 컬럼 상한 `VARCHAR(255)` − 입력 key 상한 221자 = 내부 suffix 여유 34자
- **신뢰도/한계**: 역사 기록이며 D-081로 대체; provider call 수, timeout, unknown-result 복구는 현재 [ADR-0026](ADR-0026-paypal-sandbox-payments.md) / [ADR-0029](ADR-0029-order-payment-recovery-contract.md) 계약과 무관
- **정본 링크**: [capacity-claim-register](../capacity-claim-register.md) §5 용량 주장 미등록, [D-070/D-081](../../00-governance/decision-log.md)

## 관련 자료

- [D-070 / D-081](../../00-governance/decision-log.md)
- [FR-002 / FR-010 / FR-017](../../01-requirements/requirements-index.md)
- [PR #129](https://github.com/Neo1228/ATLAS/pull/129), [PR #131](https://github.com/Neo1228/ATLAS/pull/131)

## 검증 상태

- 측정: 0건, operation 저장량, 재시도 부하, replay 비율 기록 부재
- 계산: `VARCHAR(255)` − 입력 key 221자 = 내부 suffix 여유 34자
- 가정: 같은 operation 재전달이 provider에서 동일 결과 반환, key 최대 221자
- 설계상 제외: provider call 수, timeout, unknown-result 복구는 ADR-0026과 ADR-0029 계약
- 실험 후속: [#127](https://github.com/Neo1228/ATLAS/issues/127), D-081
