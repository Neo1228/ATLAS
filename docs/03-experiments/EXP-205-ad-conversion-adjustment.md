# EXP-205 광고 전환 환불 보정 검증

- 상태: 검증 완료
- 날짜: 2026-12-16
- 관련: [#1308](https://github.com/Neo1228/ATLAS/issues/1308), [ADR-0183](../02-decisions/adr/ADR-0183-ad-conversion-refund-adjustment.md), [D-276](../00-governance/decision-log.md)

## 목적

- 원 전환 이벤트를 수정하지 않고 완료 환불을 별도 `RETRACT` 보정으로 멱등 반영하는지 PostgreSQL 통합 시험으로 확인한다.
- 전환 가치·ROAS와 전환 수가 원 전환과 보정 합계를 일관되게 반영하는지 확인한다.

## 조건

- 테스트: `AdServingIntegrationTest.refundsAdjustConversionValueIdempotentlyWithoutMutatingOriginalConversion`
- 원 전환: 주문 항목 수량 2, 단가 10,000원, 할인 0 → 원 전환 가치 20,000,000,000 micro-won.
- 환불 1: `PENDING` 상태로 삽입 후 보정 0건 확인, `COMPLETED`로 바꾼 뒤 10,000,000,000 retract 1건.
- 환불 2: 같은 주문 항목 두 번째 수량 `COMPLETED` 환불 1건 추가 retract, 순액 0.
- 실행: `JAVA_HOME=/opt/homebrew/opt/openjdk@25 ./gradlew :Atlas-application:test --tests 'com.atlas.ad.AdServingIntegrationTest' --console=plain`

## 결과

- PENDING 환불은 보정 0건, 전환 가치 20,000,000,000 유지.
- 첫 번째 완료 환불 후 전환 수 1, 전환 가치 10,000,000,000.
- 두 번째 완료 환불 후 전환 수 0, 전환 가치 0, 보정 행 2개.
- 같은 reconciliation 반복 시 새 보정 0건(멱등).
- `ad_event` 원 전환 `value_micros`는 20,000,000,000 그대로이며, `UPDATE`는 DB trigger로 거부.
- `ProductChangeEventIntegrationTest` 등 함께 실행한 43개 대상 테스트 통과(중간 실패 1건은 시험 fixture 수정 뒤 통과).

## SLO·처리량 시나리오(측정 전 가정)

- 가정 트래픽: 광고 전환 100건/s, 그중 10%가 환불 완료(10건/s), 부분 환불 포함 2행/건 = 20건/s 보정.
- 대조 주기 기본 30초, batch 200건이면 steady-state 보정 지연 p95 목표 60초 이하를 가정한다. 30초 내 20건/s×30s=600건 backlog면 batch 200의 3 poll(최대 90초)이 필요하므로, 목표를 맞추려면 batch-size를 600 이상으로 조정하거나 poll 주기를 10초로 줄여야 한다.
- 부하·지연 실측은 아직 하지 않았다. 측정 전에는 위 수치를 달성 증거로 사용하지 않는다. 측정 시 판정 지표는 보정 lag p95/p99, replay 중복 0, 원 전환 불변, `/stats` 순액 일치, 환불 transaction 지연 악화 여부다.

## 한계

- 분쟁·역전 보정의 자동 주문 항목 배분은 미구현이며, `source_type` 계약만 열어 두었다.
- 완료 환불의 주문 항목 금액 재구성은 환불 요청 순서와 주문 항목 스냅숏 할인 배분을 따른다. 부분 환불이 비순차 실패·재시도된 운영 이력은 기존 환불 원장과 divergence를 운영 대조로 확인해야 한다.
- 일별 정산 시점 스냅샷 테이블은 추가하지 않았다. 현재 `/stats`는 조회 시점에 원 전환과 보정 합계를 계산한다.
