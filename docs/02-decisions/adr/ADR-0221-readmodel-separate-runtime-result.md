# ADR-0221: read model 분리 실행 결과

- 상태: 채택
- 날짜: 2026-12-18
- 관련: [#1363](https://github.com/Neo1228/ATLAS/issues/1363), [#1364](https://github.com/Neo1228/ATLAS/issues/1364), [ADR-0216](ADR-0216-remaining-boundary-classification-and-execution-units.md), [ADR-0220](ADR-0220-separate-runtime-execution-result.md), [ADR-0167](ADR-0167-settlement-projection-event-driven.md), [ADR-0168](ADR-0168-catalog-search-read-model-event-sync.md), [EXP-235](../../03-experiments/EXP-235-readmodel-separation-and-network-partition.md)
- 관련 결정: [D-311](../../00-governance/decision-log.md)

## 문제

- [ADR-0216](ADR-0216-remaining-boundary-classification-and-execution-units.md) 실행 단위 조건표의 독립 DB 후보 3건 중 검색 read model과 정산 조회 투영은 실행 증거 0건
- [ADR-0220](ADR-0220-separate-runtime-execution-result.md) 한계 절: 네트워크 단절(응답 없음) 실행 0건, 정지 방식은 연결 거절만 관측

## 코드 근거

- 두 역할 모두 별도 JVM과 별도 PostgreSQL로 띄우는 설정이 이미 존재, 신규 코드 0건
  - 검색 read model: `ProductSearchReadModelConfiguration`이 `atlas.catalog.search-read-model.enabled=true`에서만 저장소 조립, `datasource.url`이 전용 PostgreSQL, schema는 `db/catalog-search`의 별도 Flyway 이력
  - 정산 조회 투영: `SettlementProjectionConfiguration`과 `SettlementProjectionConsumerConfiguration`이 `atlas.settlement.projection.enabled=true`에서만 조립, schema는 `db/settlement-projection`
  - 두 역할 모두 원본 앱 DB를 기동에 쓰고 연결 수는 `ATLAS_DB_POOL_MAX=2`로 줄이며 `atlas.scheduling.enabled=false`로 worker를 끔(`application.yml`의 해당 주석과 [operations-guide](../../operations-guide.md))
- 정산 항목 이벤트는 V41 트리거 `settlement_entry_event_capture`가 만들고 기본은 `DISABLE`, 켜기 전 항목은 backfill 대상

## 측정 결과

[EXP-235](../../03-experiments/EXP-235-readmodel-separation-and-network-partition.md), 실제 PayPal Sandbox, 단일 호스트, 최종 run 1회, 시간 값은 host load 오염 구간 포함으로 맥락용

| 항목 | 검색 read model | 정산 조회 투영 |
|---|---|---|
| 정지 방식 | JVM `kill -9`와 전용 DB `docker stop -t 0` | 동일 |
| 정지 구간 | 70.1초 | 67.4초 |
| 정지 중 consumer lag 증가 | 15에서 472 | 80에서 4,583 |
| 시작 뒤 수렴 | 상품 515행 일치 | 원장 항목 8,508개와 판매자 24명 잔액 일치 |
| 유실, 초과, 불일치 | 0, 0, 0 | 판매자 불일치 0, `drift` 0 |
| 중복 행 | 0 | 0 |
| JVM 준비 시점 consumer lag | 0 | 0 |
| 정지 중 원본 앱 | 쓰기 555건 전부 2xx, 공개 검색과 health 200, 실제 checkout PAID와 capture 1건 | 원장 쓰기 SQL 오류 0건, 실제 checkout PAID와 capture 1건, health 200 |
| 전용 DB 유실 복구 | `TRUNCATE` 뒤 재색인 1,051건 복구, 재실행 `applied` 0 | 해당 절차 0건(투영은 원장에서 `COPY`로 재생성, 실행 0건) |
| 끄는 순서 첫 단계 | 미해당 | 트리거 `DISABLE` 뒤 이벤트 행과 투영 불변, 원장 쓰기 계속 |

네트워크 단절(location B 한 곳, 20초, 앱 timeout 기본값 connect 250 ms와 read 2초)

| 시나리오 | hang | refuse | latency 5,000 ms | slow 1,000 ms |
|---|---|---|---|---|
| 취소 요청 응답 | 200 `CANCEL_PENDING`, 2.2초 | 200 `CANCEL_PENDING`, 0.13초 | 200 `CANCEL_PENDING`, 2.2초 | 200 `CANCELLED`, 1.2초 |
| 단절 중 process | `PENDING`, `attempts=0`, 종결 0건 | 동일 | 동일 | 미해당(즉시 종결) |
| 수렴 | `CANCELLED`, 재고 원복, PayPal 호출 0건 | 동일 | 동일 | 동일 |

- 승인 뒤 claim 도중 hang: 단절 중 `PAYMENT_PENDING`, 해제 뒤 PAID, PayPal capture 정확히 1건
- 환불 도중 B 재입고 hang: PayPal 환불 정확히 1건, B 재입고 1회, 재입고만 `PENDING` 대기 뒤 수렴

## 결정

1. 검색 read model과 정산 조회 투영을 별도 JVM과 별도 PostgreSQL로 실행하는 경계로 확정, [ADR-0216](ADR-0216-remaining-boundary-classification-and-execution-units.md) 조건표의 독립 DB 후보 3건이 모두 정지, 시작, 수렴 실행 증거 보유
   - 기본값 꺼짐과 운영 전환 판단은 변경 0건: 검색 read model의 운영 전환 기각은 [ADR-0168](ADR-0168-catalog-search-read-model-event-sync.md) 유지, 이 ADR은 실행 가능성과 정지 안전만 확정
2. 정지의 안전 조건
   - 원본 앱의 쓰기, checkout, 기존 공개 검색 경로의 read model 의존 0건(관측: 정지 동안 전부 성공)
   - 정지 동안 변경 이벤트와 원장 항목 이벤트는 Kafka에 보관되고 같은 consumer group으로 시작하면 자동 수렴
   - 중복과 순서 역전은 version-gated upsert(검색)와 `ledger_entry_id` 고유 키(정산)가 흡수
3. rollback과 in-process 복귀 절차
   - 검색 read model: 호출 측을 `GET /api/read-model/products/search`에서 원본 `GET /api/products/search`로 되돌리고 read model JVM과 DB를 정지(원본 경로는 정지 동안 200 관측), 필요 시 `atlas.catalog.change-event-relay.enabled=false`와 read model flag를 끄고 재시작(검색 read model은 [EXP-239](../03-experiments/EXP-239-redeploy-kill-and-readmodel-rollback.md) `readmodel-rollback1` 관찰, 정산은 실행 0건)
   - 정산 조회 투영: 트리거 `DISABLE`(실행함) 뒤 relay 끔과 투영 JVM과 DB 정지, 원장(`settlement_entry`)이 정본이라 투영은 언제든 재생성(`scripts/db/rollback/V41__undo_settlement_entry_event_outbox.sql` 실행 0건)
   - 복귀 전 조건: 호출 측이 원본 경로로 이미 전환되어 있을 것
   - 데이터 복구: read model DB 유실은 재색인 트리거로(실행함), 정산 투영 DB 유실은 원장 `COPY` 재생성(실행 0건)
4. 네트워크 단절의 분류
   - 앱은 응답 없음(hang)과 읽기 timeout 초과 지연을 연결 거절과 같은 "원격 결과 불확실"로 취급해 종결을 선언하지 않고 같은 reservation ID로 재시도
   - 차이는 호출이 돌아오는 시간뿐(2.2초 대 0.13초), 단절 구간 `attempts`는 모두 0이라 재시도 한도(`max-attempts` 8)에 계산되지 않아 단절 시간 상한 0건
   - read timeout보다 짧은 지연(1,000 ms)은 실패 없이 느려지기만 함
   - location 호출의 timeout 기본값(connect 250 ms, read 2초)은 이 관측의 전제, 값을 바꾸면 재검증 대상
5. 하네스 유지
   - `load-tests/readmodel-separation/`: 두 역할 정지와 시작, 대조군, 재색인, 트리거 `DISABLE` 단계
   - `load-tests/split-location-e2e/flow-location-partition.mjs`와 `PARTITION_FLOW=1`: hang, refuse, latency, slow 단절 시나리오

## 한계

- 단일 호스트, 시나리오당 1회, 단일 broker, 시간 값은 host load 오염 구간 포함
- 정지 방식은 SIGKILL과 즉시 정지, 정상 종료와 DB만 정지하는 조합 실행 0건
- flag를 끄고 앱을 재시작하는 rollback 단계와 V41 rollback SQL 실행 0건
- 이벤트 보관 기간(72시간)을 넘는 정지, 대량 backlog, 3 broker 구성 실행 0건
- 합성 분개는 SQL 픽스처, 실제 capture는 구간당 1건
- 네트워크 단절은 location B 한 곳, app PostgreSQL 단절 실행 0건, 단절 20초 1조건
- hang과 거절의 해제 뒤 수렴 시간(4.6초 대 15.8초)은 각 1회라 방식 차이 해석 제외
