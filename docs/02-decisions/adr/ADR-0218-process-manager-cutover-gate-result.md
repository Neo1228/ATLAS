# ADR-0218: process manager 3종 cutover

- 상태: 채택
- 날짜: 2026-12-17
- 관련: [#1364](https://github.com/Neo1228/ATLAS/issues/1364), [ADR-0207](ADR-0207-order-payment-result-process-manager.md), [ADR-0208](ADR-0208-checkout-payment-result-process-manager.md), [ADR-0209](ADR-0209-refund-payment-result-process-manager.md), [runbook](../eda-cutover-runbook.md)
- 관련 결정: [D-306](../../00-governance/decision-log.md)

## 문제

- order, checkout, refund process manager의 flag가 운영 설정에서 true이나 통합 시험의 기본 경로는 기존 동기 경로
- 운영 경로가 시험되지 않는 공백, old path 삭제 근거 0건

## 결정

1. 시험 기본 경로를 process manager로 전환하고 gate 시험 실행
   - 1차: 16건 실패(5개 시험 클래스 72건), 원인은 harness 공백 31건과 시험 계약 4종
   - harness에 process worker와 되감기를 추가하고 시험 계약을 단계별 transaction 기준으로 수정
2. old path와 flag 삭제
   - `OrderServiceImpl.applyPaymentLegacy`, `CheckoutPaymentServiceImpl.applyPaymentResultLegacy`, `OrderRefundServiceImpl` 환불 즉시 반영 분기
   - `atlas.order.payment-process.enabled`, `atlas.checkout.payment-process.enabled`, `atlas.refund.payment-process.enabled`
   - scheduler는 조건 없이 기동
3. 사용자 응답 계약 변화
   - 결제 반영 중 후속 단계(fulfillment, 매출 기록) 실패 시 앞 단계 결과는 유지, 실패 단계만 재시도, 요청은 성공 응답
   - 환불 요청별 `FULLY_RECORDED`는 완료 시점의 주문 전체 환불 여부 기준이므로 동시 환불에서 1건 이상

## 한계

- rollback은 flag가 아니라 이전 release 배포, 삭제 전 rollback 실행 시험 0건, 삭제 뒤 이전 release 재배포 관찰은 [EXP-233](../03-experiments/EXP-233-real-paypal-load-and-fault.md) `redeploy2`와 [EXP-239](../03-experiments/EXP-239-redeploy-kill-and-readmodel-rollback.md) `redeploy-kill1`
- 부하와 GUI 증거 미수행
