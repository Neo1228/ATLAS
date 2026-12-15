# ADR-0183: 광고 전환 환불 보정과 불변 전환 원장

- 상태: 채택
- 날짜: 2026-12-16
- 관련: [#1308](https://github.com/Neo1228/ATLAS/issues/1308), [ADR-0173](ADR-0173-ad-retail-media-order-attribution.md), [ADR-0175](ADR-0175-ad-click-attribution-token-reconciliation.md), [transaction-integrity-design](../transaction-integrity-design.md), [EXP-205](../../03-experiments/EXP-205-ad-conversion-adjustment.md)
- 관련 결정: [D-276](../00-governance/decision-log.md)

## 문제

- 전환은 `PAID` 시점에 `ad_event`에 한 번 기록되고, 결제 후 환불·분쟁·부분 취소가 전환 가치를 바꾸는 경로가 없었다.
- 공개 전환 API는 일치 주문 항목을 모두 합산했지만 서버 reconciliation은 첫 항목만 사용해 같은 주문의 전환 가치가 기록 경로에 따라 달라질 수 있었다.
- 원 전환 이벤트를 직접 수정하면 광고비 정산·ROAS 이력의 근거가 사라진다.

## 결정

1. **불변 원 전환과 항목 스냅숏**
   - `ad_conversion_item`에 전환 시점의 일치 주문 항목별 `value_micros`를 저장하고, 공개 API와 reconciliation 모두 항목 전체 합계를 전환 가치로 쓴다.
   - `ad_event`의 `bid_id + CONVERSION` 부분 유일 인덱스와 `UPDATE`/`DELETE` 거부 trigger로 원 전환을 DB에서 고정한다.
2. **별도 보정 원장**
   - `ad_conversion_adjustment`에 `RETRACT`/`RESTATE`, 사유, 부호 있는 `delta_value_micros`, `adjustment_key` 유일성, `source_type`/`source_id`, 발생·기록 시각을 저장한다.
   - 환불 보정은 `RETRACT` 음수 금액이며, 같은 `adjustment_key` 재적용은 0행으로 끝나 멱등이다.
3. **비동기 대조 경계**
   - `AdServingService.reconcileConversionAdjustments()`가 전환 이벤트를 keyset으로 훑고 `OrderService.findAttributionRefunds(orderId)`가 돌려주는 완료 환불(`NOT_APPLICABLE`, `COMPLETED`)만 읽는다.
   - 주문 환불 transaction에서 광고 모듈을 호출하거나 주문 outbox를 추가하지 않는다. PENDING·UNKNOWN·FAILED 환불은 보정을 만들지 않고, 완료로 바뀌면 다음 poll에서 한 번 반영한다. 광고 장애는 환불 완료를 막지 않고, 환불 장애는 전환·보정 스케줄러를 막지 않는다.
   - reservation 행 `FOR UPDATE`로 전환별 보정 합계를 직렬화하고, 보정 합계가 원 전환 가치를 넘지 않도록 `remaining` 상한을 둔다.
4. **집계와 ROAS**
   - `/stats`는 원 전환 가치와 보정 합계를 더한 순액을 전환 가치·ROAS에 쓴다. 원 전환 가치는 `ad_event.value_micros`에 그대로 남는다.
5. **검증과 한계**
   - `AdServingIntegrationTest`에서 PENDING 환불 무시, COMPLETED 부분·전액 환불 순차 보정, 중복 poll 멱등, 원 전환 값 불변, ROAS/전환 수 변화를 PostgreSQL로 검증한다.
   - 분쟁·역전은 보정 원장의 `source_type`으로 수용할 수 있지만 주문 항목별 금액 배분 계약이 아직 없어 자동 연결하지 않는다. 일별 정산 스냅샷 고정은 후속 운영 요구가 생길 때 별도 결정한다.
   - 처리량·지연 SLO는 EXP-205에 시나리오와 가정을 적었고, clean 부하 측정 전에는 수치를 확정하지 않는다.

## 대안

- 원 전환 이벤트 수정/삭제: 이력·감사 추적 불가로 기각, DB trigger로 차단.
- 주문 환불 transaction에서 광고 보정 직접 호출: 환불 transaction이 광고 장애에 묶이고 모듈 경계가 약해져 기각.
- 주문 outbox 추가: 환불 commit 즉시 이벤트를 내보낼 수 있지만 새 표·relay·운영자가 필요하고, 완료 환불 사실은 이미 order table에 내구적으로 남아 있어 대조 읽기로 충분하다고 판정. 보정 p95 SLO가 poll 간격보다 타이트해지면 이 선택을 재검토한다.

## 결과

- 원 전환 불변, 환불 보정 멱등, 통계 순액 반영, 공개/서버 경로 전환 가치 일치.
- migration V62와 `config/module-table-ownership.txt`에 `ad_conversion_*` 소유권 등록.
- 자동 보정 범위는 완료된 주문 환불이며 분쟁·역전 자동 배분은 후속 작업이다.
