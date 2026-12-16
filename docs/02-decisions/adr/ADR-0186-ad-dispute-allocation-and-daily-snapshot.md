# ADR-0186: 광고 전환 분쟁·역전 보정과 일별 스냅숏 고정

- 상태: 채택
- 날짜: 2026-12-16
- 관련: [#1308](https://github.com/Neo1228/ATLAS/issues/1308), [ADR-0183](ADR-0183-ad-conversion-refund-adjustment.md), [EXP-208](../../03-experiments/EXP-208-remaining-limits-measurement.md)
- 관련 결정: [D-279](../00-governance/decision-log.md)

## 문제

- 광고 전환 보정은 완료 환불만 자동 반영했고 provider 분쟁·역전은 `source_type` 계약만 열어 둔 미구현 경계였다.
- `/stats`는 과거 날짜도 조회 시점의 원 전환과 보정 합계로 재계산해, 운영자가 본 값이 뒤의 보정으로 바뀔 수 있었다.

## 결정

1. **Provider 손실의 항목 배분**
   - payment는 `PaymentService.findPostedLosses(orderId, checkoutId)`로 `POSTED` 상태의 `DISPUTE`/`REVERSAL` 조정만 소유 테이블에서 읽는다.
   - order는 `OrderService.findAttributionLosses(orderId)`에서 완료 환불과 앞선 provider 손실을 뺀 주문 항목 잔액에 비례 배분하고, 나머지는 결정적 순서로 배분한다.
   - ad는 주문 항목별 loss를 `RETRACT` 보정으로 멱등 기록한다. 키는 `ad-provider-loss:<bidId>:<adjustmentId>:<orderItemId>`, `source_type`은 `PAYMENT_DISPUTE`/`PAYMENT_REVERSAL`이다. 원 전환과 잔여 상한 규칙은 유지한다.
2. **일별 스냅숏**
   - `ad_conversion_daily_snapshot`은 캠페인·UTC 날짜당 한 행으로 원 전환 합계, 보정 합계, 순액, 전환 수, 캡처 시각을 저장한다.
   - 첫 캡처는 `ON CONFLICT DO NOTHING`으로 멱등이며, UPDATE/DELETE는 DB trigger로 거부한다.
   - `/stats`는 저장된 날짜는 스냅숏 순액과 전환 수를, 아직 캡처하지 않은 날짜는 라이브 값을 사용한다. 스케줄러는 전날 UTC 스냅숏을 보정 reconciliation 뒤 캡처한다.
3. **검증**
   - refund 뒤 reversal이 남은 가치만 차감하고 재실행에 멱등인지, dispute가 `HOLD`에서는 적용되지 않고 `POSTED` 뒤 적용되는지, 다중 항목 checkout에서 이미 환불된 항목을 제외하는지 PostgreSQL 통합 시험으로 검증한다.
   - 스냅숏 첫 캡처·재실행 멱등, 이후 환불에도 고정값 유지, DB 불변을 검증한다.

## 대안과 한계

- 주문 환불·분쟁 transaction에서 광고 모듈을 직접 호출하지 않는다. 주문·결제는 소유 테이블의 읽기 계약만 제공하고 광고 대조가 비동기로 따라간다.
- provider 데이터에는 주문 항목별 귀속이 없어 잔액 비례 배분을 선택했다. provider-originated `REFUND`와 `CREDIT_BACK` 양수 복원은 이번 범위 밖이다.
- 과거 날짜의 스냅숏 backfill 도구는 없다. 운영 배포 뒤 첫 달부터 날짜별 캡처가 쌓이며, 캡처 전 날짜는 라이브 계산을 유지한다.
