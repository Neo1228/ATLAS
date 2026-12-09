# ADR-0162: capture 환불 합계 상한의 DB 최종 가드

- 상태: Accepted
- 날짜: 2026-12-09
- 관련 결정: [ADR-0133](ADR-0133-refund-and-provider-adjustment-shared-lock.md), [ADR-0030](ADR-0030-paypal-currency-boundary.md), [ADR-0100](ADR-0100-settlement-ledger-guards.md), [ADR-0116](ADR-0116-chargeback-credit-back-refund-race-and-dispute-hold-read-cost.md)
- 근거: [EXP-179](../../03-experiments/EXP-179-refund-money-invariants.md)
- 추적: [Issue #1219](https://github.com/Neo1228/ATLAS/issues/1219)

## 문제

| 항목 | 현재 |
|---|---|
| 상한 검사 | `PaymentRefundWorkflow`가 `payment_attempt` 행 잠금 아래에서 합계를 읽고 검사 |
| 위험 | 잠금을 잡지 않는 경로가 생기면 두 트랜잭션이 같은 합계를 읽고 capture 초과 환불 |
| 변이 측정 | 잠금 제거 시 64 스레드에서 10,007원 capture에 38,445원 수락 |
| 환불 센트 | 누적 반올림이 capture 마지막 센트를 먼저 가져가 남은 원화 환불 불가(10,007원 = 751센트) |

## 결정

1. **마지막 센트 보존(앱)**: 원화 전액에 닿지 않는 환불의 누적 목표를 `capture 센트 - 1`로 제한
2. **DB 지연 제약 트리거(V40)**: 환불 작업 INSERT, 조정 INSERT, 조정의 `POSTING`/`POSTED` 전이에서 커밋 직전 `payment_attempt` 행을 `FOR NO KEY UPDATE`로 잠그고 합계를 다시 읽어 원화·센트 상한을 넘으면 `payment_refund_exceeds_capture`(23000)로 거절
3. **환불 합계 정의 위치**: DB 함수 `payment_attempt_refunded`(트리거용), `PaymentRefundRepository.refundedTotalsForAttempt`(앱), `ledger-audit.sql`(점검)이 같은 정의를 따로 갖고 통합 시험이 일치를 보장
4. **점검 5개 추가**: 환불 상한, 항목 수량 상한, 주문 환불 반올림 잔차, 주문-결제 금액 일치, capture 분개 금액
5. **앱 잠금 유지**: row lock + advisory lock(ADR-0133) 변경 0건

## 대안과 trade-off

| 대안 | 판단 |
|---|---|
| 앱 잠금만 유지 | 새 경로의 잠금 누락을 DB가 막지 못함, 변이에서 38,445원 수락 |
| 조건부 UPDATE(카운터 행) | 측정에서 처리량이 가장 높았으나 카운터 행과 환불 합이 두 정의로 갈림, 기존 경로 전부 이관 필요 |
| SERIALIZABLE 재시도 | 재시도 1,571회(대표 칸), p95 최대 증가 |
| advisory lock만 | 같은 키 공간 경로만 직렬화, DB 보장 0건 |
| 트리거를 `FOR UPDATE`로 | 외래 키 `KEY SHARE`와 맞물려 교착(40P01) 발생, `NO KEY UPDATE`로 해결 |
| 일반 CHECK 제약 | 합계는 다른 행에 걸치므로 단일 행 CHECK로 표현 불가 |

## 측정

- 앱 경로 정상 흐름: 이미 잠근 행의 재잠금, 추가 대기 0건
- 트리거 추가 비용: 연결 8개 6쌍 교대, 결정/s 중앙 1,597 → 1,446(-9.4%), p95 12.9 → 18.6ms, host load1 4.4–6.6
- 잠금 없는 8개 작성자 경쟁: 3개 커밋(9,000원), 5개 23000 거절

## 결과

- 앱 잠금이 빠진 경로의 capture 초과 환불 차단
- 환불 FX 마지막 센트 결함 수정
- 트리거 거절의 앱 표면은 500(정상 흐름 발동 0건)
- 롤백: `scripts/db/rollback/V40__undo_payment_refund_cap_guard.sql`

## 재검토 조건

- 트리거 추가 비용이 환불 p95 예산을 넘는 측정이 나올 때
- 환불 경로의 쓰기 TPS가 단일 `payment_attempt` 행 대기로 병목이 될 때(조건부 UPDATE 재검토)
- 환불 합계 정의가 바뀔 때(함수, 저장소, 점검 파일 동시 변경)
