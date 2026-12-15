# ADR-0011: 총액 캡처 정산 원장

- 상태: ✓ 확정
- 날짜: 2026-11-04
- 결정 ID: [D-066, D-071](../../00-governance/decision-log.md)
- 관련 요구사항: Q-006
- 관련 Issue: [Issue #115](https://github.com/Neo1228/ATLAS/issues/115)

## 배경

초기 원장 설계는 `PaymentAttempt`의 AUTHORIZE/CAPTURE/VOID operation 결과 재조정 방식. 현재 provider 연동은 PayPal Sandbox이며 [ADR-0026](ADR-0026-paypal-sandbox-payments.md)에 정의
Internal ledger는 확인된 capture/refund 기록. Provider/bank statement reconciliation, fee/reserve와 회계 정정 정책은 [Q-006](../../01-requirements/requirements-index.md#assumptions-and-open-questions)에서 관리

## 결정

- `CAPTURED` 상태가 확인된 PaymentAttempt 각각에 append-only 이중기입 원장 기록
- Campaign capture gross는 해당 OrderItem snapshot 합계
- Cart checkout은 BuyerCheckout 전체 gross를 한 번 기록하고 Seller별 PurchaseOrder allocation 합계는 checkout total과 일치
- 통화는 KRW
- 차변은 `PSP_CLEARING`, 대변은 `SELLER_PAYABLE`이며 두 항목의 금액은 동일한 gross 금액
- 원장 원천 키는 `attemptId`
- 같은 attempt, checkout, gross, Seller allocation facts replay는 no-op; 다른 payload 재사용은 conflict
- Campaign Order 또는 Cart의 모든 Seller Order를 `PAID`로 전환하고 inventory를 claim하는 transaction에 journal, entries, allocations 포함
- PaymentAttempt의 `CAPTURED`는 PSP 호출 뒤 먼저 commit
- 후속 실패 시 order, inventory, ledger rollback 후 같은 attempt로 reconciliation 재시도
- `Atlas-settlement`은 원장 계약과 테이블 소유, `Atlas-order`는 확인된 capture facts 전달
- 역방향 모듈 의존 미생성
- Flyway migration은 `Atlas-application` 소유

## 현재 경계와 미결 정책

이 원장은 내부 capture receivable/payable 기록이며 PSP 실제 정산 완료 증명과 무관. 아래 항목은 별도 결정 전까지 미구현

- PSP 거래 증빙의 수집, 대조 및 unmatched/duplicate provider transaction 대응
- 수수료, 보류금, 순지급액, 지급 일정, 실행, 실제 송금
- provider refund 실행, 회계 정정, reversal, claim 이후 재고 영향
- 여러 통화, Seller를 한 Order에 합치는 정책

## 근거와 대안

- 내부 capture 상태와 현재 `OrderItem` snapshot만으로 외부 PSP 계약을 가장하지 않고 Q-006의 원장 영역 독립 검증
- 단순 capture-event log는 계정 잔액을 표현하지 못하므로 owner가 선택한 이중기입 계약에 맞지 않아 제외
- 수수료, 보류, 지급, 환불까지 함께 계산하는 모델은 Q-006 결정 전 정책을 전제로 다음 단계로 이연

## 검증

- `attemptId` unique constraint와 transaction 단위의 두 entry 기록으로 재시도 멱등성 보장
- confirmed capture 하나에는 같은 gross 금액의 `PSP_CLEARING` debit과 `SELLER_PAYABLE` credit이 각각 하나
- AUTHORIZED, PENDING/UNKNOWN, DECLINED, VOIDED에는 원장 미생성
- ledger insert 실패 시 order PAID transition과 inventory claim의 동시 rollback, 동일 attempt 재조정으로 재적용
- 기존 payment attempt의 상태 의미, provider call 수, inventory conservation 불변

## 판단 근거

- [D-066](../../00-governance/decision-log.md), [Q-006](../../01-requirements/requirements-index.md#assumptions-and-open-questions), [Issue #115](https://github.com/Neo1228/ATLAS/issues/115)
- [ADR-0008: Catalog, Cart, Order 경계](ADR-0008-catalog-cart-order-boundaries.md)
- [D-056: UUIDv7 식별자](../../00-governance/decision-log.md)

## 근거 보강

- **주장**: 확인된 `CAPTURED` PaymentAttempt마다 append-only 이중기입 원장 1쌍, 차변 `PSP_CLEARING`과 대변 `SELLER_PAYABLE`의 금액은 같은 gross, 원천 키 `attemptId`로 replay no-op
- **측정 환경/표본**: `설계상 제외`(원장 행 수, capture 처리량, transaction lock 시간, 대량 replay 표본 기록 부재; 근거는 unique constraint와 transaction 단위 integration test)
- **가정/가설**: capture gross가 해당 OrderItem snapshot 합계와 일치하고 단일 통화 KRW만 존재한다는 전제; Cart checkout은 BuyerCheckout gross 1회 기록과 Seller별 allocation 합계 일치 가정
- **공식/재계산**: confirmed capture 1건당 entry 2건(`PSP_CLEARING` 차변 gross + `SELLER_PAYABLE` 대변 gross), Cart는 Σ Seller allocation = checkout gross; 수치 표본 / 재계산 대상 부재
- **신뢰도/한계**: 계약 / 테스트 근거; PSP 실제 정산 완료, 수수료 / 보류금 / 순지급 / 송금, provider refund 실행, 다통화 / 다Seller 정책은 [Q-006](../../01-requirements/requirements-index.md#assumptions-and-open-questions) 미결이며 미구현
- **정본 링크**: [capacity-claim-register](../capacity-claim-register.md) §5 용량 주장 미등록, [ADR-0008](ADR-0008-catalog-cart-order-boundaries.md), [capacity-model](../capacity-model.md) §6 TPS 별도 산정

## 검증 상태

- 이중기입 원장 1쌍: `계산`(confirmed capture 1건당 entry 2건, 차변 `PSP_CLEARING` + 대변 `SELLER_PAYABLE`)
- Replay no-op: `측정`(unique constraint, transaction 단위 integration test)
- 원장 행 수, 처리량, lock 시간: `설계상 제외`(표본 기록 부재, 계약 / 테스트 근거)
- PSP 실제 정산 완료, 수수료, 송금: `운영 게이트`(Q-006 미결, 미구현)
- 다통화 / 다Seller 정책: `설계상 제외`(Q-006 별도 결정)
