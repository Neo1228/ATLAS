# ADR-0047: 승인 화면 이탈 결제 deadline 확정

- 상태: Accepted — 구현 추적: [#411](https://github.com/Neo1228/ATLAS/issues/411)
- 날짜: 2026-11-19
- 관련 결정: [ADR-0038](ADR-0038-durable-payment-recovery-workflow.md), [ADR-0046](ADR-0046-order-payment-transactional-outbox.md)

## 맥락

- 결제 승인 대기의 외부 신호(구매자 callback) 의존
- 구매자의 PayPal 승인 화면 닫기만으로 신호 영구 부재
- 코드 확인 사실:
  - `PaymentRecoveryWorker`의 `AUTHORIZATION_PENDING` + approval URL 시 `WAITING_FOR_BUYER` 전환, 반환
  - `claimDue`, `expireExhausted`의 `status = 'PENDING'`만 대상
    - `WAITING_FOR_BUYER`의 claim, `MAX_ATTEMPTS`/`RECOVERY_WINDOW_EXPIRED` 대상 배제
  - `WAITING_FOR_BUYER` 복귀 경로의 buyer callback(`activateAttemptFromBuyer`), provider phase 재개(`resumeAttempt`) 한정, 둘 다 외부 신호 요건
  - 주문, checkout 만료 sweep의 `RESERVED` 후보 조회, `PAYMENT_PENDING`/`PAYMENT_UNKNOWN` 만료 대상 배제
  - 캠페인 구매자 후속 결제의 unresolved 목록(`PAYMENT_SUBMITTED/PAYMENT_PENDING/PAYMENT_UNKNOWN/PAYMENT_VOID_PENDING/CANCEL_PENDING`) `CONFLICT` 거절
- 승인 화면 이탈 1회의 재고 예약, 캠페인 checkout slot, 후속 결제, 운영자 가시성 동시 차단
- 결제 실패/성공 아닌 상태 정리 주체 부재, `NEEDS_REVIEW` 알림 미포함

## 결정

1. `payment_attempt.approval_expires_at` 추가, 승인 대기 진입 시점 `now + atlas.payment.approval-ttl`(기본 30분) 기록
   - PayPal approval 유효기간보다 짧은 값, provider 선만료 상황 방지
2. `resumeExpiredApprovalWaits(limit)`의 deadline 경과 `WAITING_FOR_BUYER` job bounded batch `PENDING` 복귀
   - `SKIP LOCKED`, partial index(`state = 'AUTHORIZATION_PENDING' AND approval_expires_at IS NOT NULL`) 후보 스캔 초과분 비례 유지
   - 재개 사유 `last_error_code = 'APPROVAL_WINDOW_EXPIRED'` 기록
3. worker의 재개 job **provider 실제 상태 선조회**(`resolveExpiredApproval`)
   - 승인 화면 닫힘 사실만으로 void 미전송
   - 승인 화면 닫힘에도 capture 확정 여지
4. 조회 결과 승인 전(`AUTHORIZATION_PENDING` 유지) 시 결제 `VOIDED` 종료, 승인 대기 flag 해제
   - PayPal authorization 부재 시점(승인 후 `/authorize` 호출로 생성) 취소 자금 부재
   - provider cancel 호출 없는 로컬 상태 종료
5. 닫힌 결제의 ADR-0046 `APPLY` 단계 이관
   - 재고 해제, 주문 terminal 전이, 캠페인 slot 정리의 기존 `applyPayment` 경로 owner transaction 실행
   - 새 정산, 재고 로직 미생성
6. 조회의 capture/void 확정 반환 시 결과 그대로 `APPLY` 이관, 정상 복구
   - 재고 미해제
7. 조회 계속 `UNKNOWN` 시 새 side effect 미전송, 기존 규칙 `NEEDS_REVIEW` 보존

> #1342 정정: 결정 4의 `AUTHORIZATION_PENDING` 상태만으로 미승인 종결 금지. [ADR-0120](ADR-0120-provider-phase-claims-across-instances.md#1342-정정-조회와-승인-사이의-실행권-미승인-종결-근거)의 직접 조회 및 점유 기준 적용.

## SSOT와 실패 처리

- 승인 대기 여부 SSOT: `payment_attempt` 상태, `approval_expires_at`, provider 응답
  - job의 실행 의도만 보유
- deadline 참고값, **provider 조회 결과 항상 우선**
- deadline 경과에도 provider 승인/capture 확정 시 그쪽 사실
- deadline 이전 callback 기존 경로 승인
- 늦은 callback, worker 확정의 `payment_attempt` row lock 직렬화, 선점 쪽 확정, 다른 쪽 확정 상태 읽기 후 종료
- capture 확정 후 재고 해제 금지, void 확인 전 재고 해제 금지 규칙 유지

## 동시성·확장·운영

- 재개 sweep `batchSize` 상한, 매 poll 1회 실행
- 후보 부재 시 `UPDATE` 0행, 비용 인덱스 탐색 한정
- 배포 시점 backfill `first_enqueued_at + 30분` 기준
- 기존 오래된 행 즉시 due 일괄 정리, 새 행 정상 window
- 관측 지표: `atlas.payment.recovery.approval.resumed`(재개 건수), `atlas.payment.recovery.stage.jobs{work_stage="PROVIDER",status="WAITING_FOR_BUYER"}`(대기 중인 승인 수), `atlas.payment.recovery.stage.oldest_due_age_seconds`

## 검증 상태

- 상태/메서드: `COMPLETED`, `waitForBuyer`, `available`

- 통합 시험: `측정`(`PaymentApprovalAbandonmentIntegrationTest` — 경과 시 `VOIDED`/`FAILED`/재고 복원, 경과 후 승인 `PAID`, 이전 `WAITING_FOR_BUYER` 유지)
- 기존 복구 계약: `측정`(`PaymentRecoveryIntegrationTest` — fence, lease, operator requeue)
- deadline 불변식: `측정`(정상 경로 `approval_expires_at IS NOT NULL`, NULL 즉시 due)
- TTL, batch, 인덱스 값: `계산`(PT30M, batch 10, poll 1초, 인스턴스당 10건/s)
- provider approval 유효기간 / 이탈 분포: `가정`(문서 값 없음, 측정 범위 밖)
- 부하, backlog drain, 대기 건수: `설계상 제외`(부하 측정 미수행)

## ADR-0046과의 관계

- ADR-0046의 provider 결과, owner 적용 사이 유실 차단
- 이 결정의 그 앞단, **provider 작업 미시작/미종료 대기 상태** 차단
- 두 결정의 같은 `payment_recovery_job` 사용
- 이 결정의 `WAITING_FOR_BUYER` deadline, 재개 경로 추가, stage 구조 불변

## 근거 보강

- **주장**: 승인 대기 진입 시 `approval_expires_at = now + atlas.payment.approval-ttl`(기본 30분) 기록, deadline 경과 `WAITING_FOR_BUYER` job을 bounded batch로 `PENDING` 복귀 후 provider 실제 상태 선조회, 승인 전이면 `VOIDED` 종료와 기존 `APPLY` 경로 이관
- **측정 환경/표본**: 부하 측정 미수행; 코드 / migration 확인값은 TTL 기본 `PT30M`, batch size 기본 10 / 허용 1–100, poll interval 기본 1초, 부분 인덱스 `ix_payment_attempt_approval_expiry`(`state = 'AUTHORIZATION_PENDING' AND approval_expires_at IS NOT NULL`)
- **가정/가설**: 30분이 PayPal approval 유효기간보다 짧다는 전제; 실제 provider approval 유효기간 값은 문서 내 기재 없음, 승인 화면 이탈 분포도 `가정`(측정 범위 밖)
- **공식/재계산**: 재개 전이 상한 = batch size ÷ poll interval = 10건 ÷ 1초 = 10건/s(인스턴스당, provider 조회 시간 제외); deadline 없는 대기 행은 `NULLS FIRST`로 즉시 due 처리; V8 주석의 EXP-112 Q9 기록은 50만 행에서 부분 인덱스 이전 호출당 약 9천 블록
- **신뢰도/한계**: TTL / batch / 인덱스는 코드 / migration 확인, 30분 적정성 / backlog drain 시간 / 대기 건수는 `설계상 제외`(부하 측정 범위 밖); 배포 시 backfill 기준 `first_enqueued_at + 30분`은 즉시 due 일괄 정리 전제
- **정본 링크**: [capacity-model](../capacity-model.md) §12 worker와 batch 산정, [capacity-claim-register](../capacity-claim-register.md) §5 용량 주장 미등록, [ADR-0038](ADR-0038-durable-payment-recovery-workflow.md), [ADR-0046](ADR-0046-order-payment-transactional-outbox.md)
