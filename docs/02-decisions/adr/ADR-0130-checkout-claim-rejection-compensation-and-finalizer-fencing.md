# ADR-0130: claim 거절 보상과 finalizer fencing

- 상태: 결정
- 날짜: 2026-12-06
- 이슈: [Issue #1032](https://github.com/Neo1228/ATLAS/issues/1032)
- 관련 결정: [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md), [ADR-0107](ADR-0107-multi-instance-shared-state-guards.md), [ADR-0120](ADR-0120-provider-phase-claims-across-instances.md)

## 문제

- 정상 경로: 승인 뒤 원격 재고 claim `CLAIMED`일 때만 캡처
- 이전 버전·늦은 webhook으로 캡처 선확정: `INVENTORY_CLAIM_PENDING` 잔류
- `claim()`의 `REJECTED` 반환값만으로 재고 소멸 확정 불가
  - 비재시도 원격 오류도 workflow를 `RESERVED`로 남김. 이후 claim 성공 여지
- finalizer lease: `finalizer_lease_until`만 확인, 상태 쓰기에 owner 조건 부재
  - lease 만료 뒤 이전 owner 커밋 시 새 owner 쓰기 덮어쓰기 여지

## 결정

1. 캡처 보상 시작 조건: 원격 workflow 영구 종결 + 모든 location 해제
   - workflow status `FAILED`/`CANCELLED`
   - location status `RELEASED`/`FAILED`
   - 그 밖 `RESERVED`, `CLAIMED`, `PENDING`, `COMPENSATING`, `NEEDS_REVIEW`: 보상 없이 pending 유지
   - cancel 전 workflow·location `CLAIMED` 확인: claim 성공 결과를 cancel이 되돌리지 않도록 차단
2. seller order별 `order_refund_request` 재사용
   - idempotency key: `claim-rejected:<checkoutId>`
   - payment key: `order:<orderId>:claim-rejected:<checkoutId>`
   - `prepareRefundCheckout`: DB transaction 안. provider 호출: transaction 밖
   - `settlement.reserveRefund`로 미지급 송금 취소, 완료 시 `recordRefund`
3. `applyConfirmedRefund` 재고 복원·restock: `OrderState.PAID` 한정
   - claim 거절 보상 주문: `restoreClaimed`/`stage` 호출 0건
4. `compensateOwned` 호출 위치: finalizer `INVENTORY_CLAIM_PENDING` batch, `reconcileOwned` 뒤
   - 모든 seller 환불 `COMPLETED`: checkout·주문 `FAILED`/`EXPIRED`, `markOwnerApplied`
   - `PENDING`/`UNKNOWN`: pending 유지. `FAILED`: 1분 간격 WARN, pending 유지
5. finalizer fencing
   - `CheckoutFinalizerLeaseRepository.holds(checkoutId, owner)` 추가
   - `RESERVATION_PENDING` settle/compensate/failWithoutWorkflow, `CANCEL_PENDING`/`INVENTORY_CLAIM_PENDING` batch: 같은 transaction owner 확인
   - 늦은 owner: 상태 쓰기 0건, lease만 반환
6. 늦은 capture webhook 재개방 차단
   - terminal checkout + terminal 주문 + `claim-rejected:` 행: 기존 상태 반환
7. `buyer_checkout` finalizer index: `INVENTORY_CLAIM_PENDING` 포함, age gauge 추가
8. 운영 지표와 재시도
   - PENDING/UNKNOWN/FAILED claim 보상 건수와 oldest age gauge
   - checkout별 age·최신 환불 상태: `GET /api/internal/order-inventory/claim-compensations`
   - 재시도 요청·operation 결과 counter
   - `POST /api/internal/order-inventory/claim-compensations/{checkoutId}/retry`: FAILED 보상만 새 key `-rN`으로 재준비

## 대안과 절충

| 대안 | 근거 | 결정 |
|---|---|---|
| `ClaimOutcome.REJECTED` 즉시 환불 | workflow `RESERVED` 잔류, 이후 claim 성공 여지 | 기각: 환불·재고 차감 동시 발생 |
| `OrderRefundService.refund` 재사용 | PAID·fulfillment 요구, 보상 주문 부적합 | 기각: 별도 prepare 경로 |
| 새 checkout 상태와 보상 table | 상태 전이, migration, 운영 도구 증가 | 기각: 기존 상태와 refund 행 재사용 |
| 보상 실패 시 checkout 닫기 | 미환불 금액 은폐 | 기각: pending·WARN 유지 |
| finalizer 상태 쓰기 전 owner 확인 | lease 만료 뒤 늦은 쓰기 차단 | 채택 |

## 결과와 한계

- 보상: 정상 claim-before-capture 경로 대체 아님
  - 늦은 capture와 이전 버전 데이터 대상 제한 안전망
- `FAILED` 환불 자동 재시도 0건
  - provider 확정 거절 반복 시 중복·과환불 위험
- `provider_capture_id`와 FX snapshot 누락, 다중 seller provider 환불: 운영자 검토
- captured checkout을 `INVENTORY_CLAIM_PENDING`과 terminal workflow로 재구성한 PostgreSQL 통합 테스트: 추가
  - 검증: 보상 환불 완료, 정산 역분개 1건, 재고 복원 0건, 두 번째 poll 멱등
- active claim lease 동안 보상 대기, lease 해제·cancel 후 환불하는 PostgreSQL 통합 테스트: 추가
- 단위 테스트 검증: 원격 해제 gate, CLAIMED cancel 차단, 보상 완료 close, 재고 복원 생략, stale owner, FAILED 재시도
- 미측정: 보상 환불 빈도, provider 환불 지연, `INVENTORY_CLAIM_PENDING` age 분포
