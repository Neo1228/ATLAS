# ADR-0162: capture 환불 합계 상한의 DB 최종 가드

- 상태: Accepted
- 날짜: 2026-12-09
- 관련 결정: [ADR-0133](ADR-0133-refund-and-provider-adjustment-shared-lock.md), [ADR-0030](ADR-0030-paypal-currency-boundary.md), [ADR-0100](ADR-0100-settlement-ledger-guards.md), [ADR-0116](ADR-0116-chargeback-credit-back-refund-race-and-dispute-hold-read-cost.md)
- 근거: [EXP-179](../../03-experiments/EXP-179-refund-money-invariants.md)
- 추적: [Issue #1219](https://github.com/Neo1228/ATLAS/issues/1219), [Issue #1227](https://github.com/Neo1228/ATLAS/issues/1227)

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
- 트리거 거절의 앱 표면은 409 `REFUND_EXCEEDS_CAPTURE`(정상 흐름 발동 0건, 부록 참조)
- 롤백: `scripts/db/rollback/V40__undo_payment_refund_cap_guard.sql`

## 재검토 조건

- 트리거 추가 비용이 환불 p95 예산을 넘는 측정이 나올 때
- 환불 경로의 쓰기 TPS가 단일 `payment_attempt` 행 대기로 병목이 될 때(조건부 UPDATE 재검토)
- 환불 합계 정의가 바뀔 때(함수, 저장소, 점검 파일 동시 변경)

## 부록: 가드 거절의 응답 계약 (2026-12-09, Issue #1227)

### 부록 문제

가드가 발동하면 `DataIntegrityViolationException`(SQLSTATE 23000)이 `GlobalExceptionHandler`의 일반 경로로 떨어져 HTTP 500 `INTERNAL_ERROR`로 응답했다. 호출자에게는 "돈이 움직이지 않았고 같은 요청을 다시 보내도 안전한가"가 필요하고, 운영자에게는 "앱 잠금이 뚫렸다는 신호"가 필요하다. 500 하나가 두 신호를 섞고 있었다.

### 부록 사실

| 항목 | 내용 |
|---|---|
| 정상 경쟁에서 도달 | 0건. 잠금 없는 작성자가 항상 앱의 `FOR UPDATE` 뒤에 줄을 서므로 앱 요청의 패배 0건. 64 스레드 앱 경로 시험의 가드 거절 0건 |
| 도달하는 경우 | 앱의 행 잠금이나 합계 읽기가 빠진 경로(새 코드, 합계 정의 불일치)에서만 |
| 거절 시점 | 환불 작업 예약 트랜잭션의 커밋. 이후에 나가는 PayPal 호출은 0건 |
| 주문 계층 | 결제 환불 예약이 주문 환불 예약과 한 트랜잭션이라 가드 거절은 주문 환불 요청과 정산 예약까지 함께 롤백. 남는 행 0건 |
| 재시도 | 같은 Idempotency-Key로 다시 보내면 새 요청으로 처리되고, 앱이 현재 합계로 판단해 400(`Refund exceeds the captured payment amount`)으로 수렴 |

### 부록 대안

| 대안 | 호출자 | 운영자 | 판단 |
|---|---|---|---|
| (a) 409만 매핑 | 정확한 신호 | 5xx 가용성 알림에 안 잡혀 발동을 모름 | ✗ 기각: 불변식 위반이 조용히 지나감 |
| (b) 500 유지, 로그와 metric만 | "서버 결함"으로 읽혀 게이트웨이와 클라이언트가 5xx 재시도 | 가용성 SLO(99.9%)가 한 건으로 흔들리고 원인과 무관한 5xx와 구분 불가 | ✗ 기각: 요청은 안전하게 거절됐는데 서버 장애로 기록 |
| (c) 409 매핑 + ERROR 로그 + counter + 알림 | 정확한 신호, 재시도 안전 | 전용 알림이 발동 즉시 알림 | ✓ 결정 |

### 부록 결정

1. `GlobalExceptionHandler`가 `SQLSTATE 23000`이고 메시지에 `payment_refund_exceeds_capture`가 있는 무결성 위반을 HTTP 409 + `code: REFUND_EXCEEDS_CAPTURE`로 응답(기존 `SEPARATION_OF_DUTIES` 처리와 같은 방식, 새 클래스 0건). 다른 무결성 위반은 500 유지
2. ERROR 로그에 가드 메시지(attempt id, 합계)를 남기고 counter `atlas.payment.refund.cap.guard.violations`(Prometheus `atlas_payment_refund_cap_guard_violations_total`)를 증가
3. 알림 `AtlasRefundCapGuardTriggered`(10분 증가량 > 0, severity page, `observability/alerts.yml`)
4. 정상 흐름에서 0이어야 하므로 이 counter가 0을 넘으면 사고로 취급: ERROR 로그의 attempt id로 `ledger-audit.sql`의 `PAYMENT_REFUND_EXCEEDS_CAPTURE`와 앱 잠금 경로를 점검

### 부록 검증

- `OrderRefundLifecycleIntegrationTest.refundCapDatabaseGuardRejectionIsConflictWithoutMovingMoneyAndRetryConverges`: 실제 PostgreSQL, 판매자 환불 HTTP 경로. 앱의 합계 읽기를 0으로 속여 가드만 남기고 409 `REFUND_EXCEEDS_CAPTURE`, 환불 작업 행 증가 0건, 주문 환불 요청 행 0건, PayPal 환불 호출 0건, ERROR 로그와 counter 1회, 같은 key 재시도가 400으로 수렴하고 counter 불변을 확인
- `GlobalExceptionHandlerTest`: 표식이 없는 23000과 다른 SQLSTATE는 500 유지
- `observability/alerts.test.yml`: 증가 시 발동, 증가 없으면 침묵(`promtool test rules`)

### 부록 재검토 조건

- 운영에서 counter가 0을 넘으면: 원인(잠금 누락 경로나 합계 정의 불일치)을 고치고, 클라이언트가 이 409를 재시도 루프로 처리하는 사례가 확인되면 코드와 응답 문구 재검토
- 가드를 건너뛰는 정상 경로(예: provider 발 환불을 앱 잠금 없이 기록하는 경로)가 생길 때: 그 경로의 거절 응답 계약 별도 결정
