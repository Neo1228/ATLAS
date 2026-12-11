# ADR-0167: 정산 조회 투영의 별도 JVM·DB 분리, 기본 경로 미도입과 옵트인 보존

- 상태: Accepted(`✗` 기본 경로 미도입, 사용자 승인 전 에이전트 제안; 승인 여부는 확인하지 못함)
- 날짜: 2026-12-11
- 관련 결정: [ADR-0103](ADR-0103-eda-read-projection-deferred-event-contract-and-signals.md)(결정 1 투영 미도입 유지), [ADR-0104](ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md)(마감 행 + 꼬리), [ADR-0067](ADR-0067-event-log-kafka-relay.md)(xmin 안전 이벤트 로그), [ADR-0143](ADR-0143-kafka-ha-and-buffer.md), [ADR-0163](ADR-0163-service-split-scoring-and-saga-pattern.md)(C1 데이터 소유권 분리가 서비스 분리의 필요 조건)
- 관련 실험: [EXP-189](../../03-experiments/EXP-189-settlement-projection-distributed.md)
- 추적: [#1250](https://github.com/Neo1228/ATLAS/issues/1250), 상위 [#1249](https://github.com/Neo1228/ATLAS/issues/1249)

## 문제

- ADR-0103은 정산 조회 투영(A3)의 정확성만 확인하고 도입을 보류. 그 뒤 ADR-0104(V10)가 잔액 읽기를 마감 행 + 꼬리로 바꿈
- 목표 3개(사전 등록): 투영 조회 p95 20 ms 이하, 투영 lag p99 5초 이하, drift 0
- 원본 쓰기 경로 악화율은 ADR-0103 H4 기준(p50 10% 이하)
- 분산 환경(JVM 여러 개, DB 분리, 3 broker Kafka)에서의 중복·역전·consumer 중지·broker 중지 측정 이력 0건

## 결정

1. **조회 투영을 기본 경로에 도입하지 않음(`✗`)**. ADR-0103 결정 1 유지
   - 근거: 필요 조건 H4(outbox 트리거의 capture 쓰기 p50 악화 10% 이하)가 엄격 해석에서 반증
   - 같은 round 쌍 p50 비 1.057, 1.122, 1.044(중앙값 1.057), p95 비 1.003, 1.053, 1.010
   - 판정 규칙(사전 등록): 필요 조건 중 하나라도 반증이면 기각
2. **구현은 옵트인으로 유지**(트리거 꺼짐, relay 꺼짐, 투영 모듈은 기동하지 않으면 영향 0)
   - V41: `settlement_entry_event`(outbox, 추가 전용), cursor, `AFTER INSERT` 트리거를 만들고 `DISABLE`
   - relay: `atlas.settlement.entry-event-relay.enabled`(기본 `false`), lease, xmin 안전 읽기, topic key = sellerId
   - 대사: relay가 판매자별 (항목 수, 부호 있는 금액 합, 항목 hash xor) 구간 값을 같은 key로 항목 뒤에 발행, 투영이 같은 구간을 계산해 비교
   - coverage audit: 원장 항목마다 이벤트 존재 여부 대조(트리거 누락 탐지)
   - 켜는 절차: `docs/operations-guide.md` "정산 조회 투영" 절
3. **별도 Gradle 모듈 없이 `atlas-settlement` 안에 두고, 별도 JVM·DB는 역할 설정으로 유지**
   - 이유: 결정 1이 기본 경로 미도입이라 별도 모듈로 둘 소유권 근거 약화. 별도 JVM + 별도 PostgreSQL 요구(원본 DB를 읽지 않는 C1 분리, ADR-0163 필요 조건)는 같은 `atlas-application` 이미지를 역할 설정으로 띄워 충족
   - 역할 설정: `atlas.settlement.projection.enabled=true`(HTTP 조회 API `/api/internal/settlement-projection`과 Kafka consumer만 켬, 기본 `false`), `atlas.scheduling.enabled=false`(`@Scheduled` worker 전체 끔), 앱 DB는 기동용으로 연결 2개
   - 투영 PostgreSQL: `SettlementProjectionConfiguration`이 DataSource를 bean으로 만들지 않고 직접 들고 있음(앱 DB 자동구성 유지), 별도 Flyway 이력 위치 `db/settlement-projection`(V1)
   - 선례: ADR-0169의 별도 consumer JVM(`atlas.notification.consumer.enabled`)과 같은 앱 이미지 역할 분리
   - 계층 배치: 서비스·저장소·DTO는 `atlas-settlement`(`SettlementProjectionService`와 `service.impl`), HTTP는 `atlas-application`의 `SettlementProjectionController`, Kafka 파싱과 metric은 `SettlementEntryEventConsumer`
   - 변경: `settings.gradle`(모듈 제거), `config/module-table-ownership.txt`(scope `projection` 유지, 소유 모듈 `settlement`), `ModularDataOwnershipTest`(scope를 migration 위치와 저장소 파일로 판정)
   - 값 계약: topic JSON은 `SettlementEntryEventResponse`(sealed)를 relay와 consumer가 같이 사용
4. **topic 계약 `schemaVersion` 1**: 항목(`kind` = ENTRY)과 대사(`kind` = CHECKSUM). 소비자는 모르는 버전과 종류에서 멈춤. producer 필드 집합은 `SettlementEntryEventPayloadContractTest`, 소비자 해석은 `SettlementEntryEventConsumerTest`

## 측정 요약 (EXP-189)

| 항목 | 결과 |
|---|---|
| 정합성(H3) | 10회 검증(정상, 중복 3,000건 재발행, 역전 7,900건, consumer 90 s 중지, broker 120 s 중지, burst 1,184 항목/s), 판매자 1,000명 불일치 0, drift 0 |
| 중복(H9) | 재발행 3,000건 = 중복 counter 3,000, 항목 수 변화 0 |
| 투영 조회(H1) | 서버 p95 8~15 ms(첫 가동 직후 71~78 ms), k6 p95 15.1~24.4 ms. clean run 0개 |
| lag(H2) | p99 0.44~0.66 s(4 run), 첫 run 5.58 s(load1 21~33, JVM 가동 직후, 원인 확정 불가) |
| 쓰기 악화(H4) | 위 결정 1의 비 |
| 현행 조회(H5) | 잔액 p95 23.83 ms, 30일 합계 p95 14.04 ms(A0 마감 + 꼬리), A0h 이력 전체 합산 28.33 / 17.05 ms |
| 조회의 쓰기 간섭(H6) | 조회 50건/s에서 원본 capture p95 악화 0건 |

## 대안과 기각 이유

| 안 | 측정(EXP-189, 항목 200만 행, 쓰기 100 tps, 조회 50건/s) | 결정 |
|---|---|---|
| A0 현행(마감 + 꼬리) | 쓰기 p50 3.06 ms, p95 7.88 ms, 잔액 p95 23.83 ms | ✓ 결정: 유지 |
| A0h 이력 전체 합산 | 잔액 p95 28.33 ms | 기준선, 현행이 아님 |
| A1 덮는 인덱스 | 쓰기 p50 3.06 ms(0%), 잔액 p95 25.63 ms(읽기 이득 작음, clean 1/3) | ✗ 기각(ADR-0103, ADR-0104와 같은 결론, 이득이 이 규모에서 측정되지 않음) |
| A2 같은 트랜잭션 upsert | 쓰기 p50 +38%, p95 +27%, 조회 p95 5.3 / 5.9 ms | ✗ 기각(쓰기 p50 10% 초과, 핫 행 구조) |
| A3 비동기 투영(이 구현) | outbox 쓰기 p50 비 중앙값 1.057(쌍별 최대 1.122), 투영 조회 서버 p95 8~15 ms, 정합 10/10 | ✗ 기본 경로 미도입, 옵트인 보존 |
| A4 materialized view | refresh 3.5 s, 2.9 s, 값이 최대 30 s 오래됨, 조회 p95 5.7 / 5.9 ms | ✗ 기각(돈을 정하는 읽기에 오래된 값) |

- 판정 기준 인용: A2 기각은 ADR-0103 A2 기각(같은 판매자 처리량 -66.6%, 교착 0.417%)과 같은 방향. 이번 측정은 고정 도착률이라 처리량 대신 지연으로 비교
- 읽기 이득 비교: 투영은 현행 대비 잔액 p95 약 2~3배 낮은 값(8~15 ms 대 23.8 ms). 그러나 조회 지연만으로는 20 ms 경계에 현행도 근접

## 결과

- 기본 동작 변경 0건(V41 트리거 꺼짐, relay 꺼짐)
- 표 추가 2개(`settlement_entry_event`, `settlement_entry_event_cursor`), 트리거를 켜면 항목마다 이벤트 행 1건(열 5개, 인덱스 2개)이 같은 트랜잭션에 쓰이고 보관·삭제는 ADR-0128 보류 상태라 증가분 정리 수단 0건
- 켠 경우 새 신호: `atlas.settlement.entry.event.relay.lag_events`, `stalled_seconds`, `unevented_entries`, 투영 쪽 `atlas.settlement.projection.lag`, `checksum.drift`
- 알려진 한계
  - 장기 트랜잭션이 xmin horizon을 붙잡으면 relay가 멈춤(ADR-0067과 같은 비용)
  - 항목 단위 투영 표(`settlement_projection_entry`)는 원장과 같은 행 수로 자라(연 12.6억 건 가정) 투영 DB 용량이 원장과 같은 규모가 됨. 보관 전략 미결정
  - backfill은 이벤트 경로 밖의 일회성 `COPY`

## 롤백

- 켠 경우: 트리거 `DISABLE`, relay 끔, 투영 JVM 중지
- 완전 제거: `scripts/db/rollback/V41__undo_settlement_entry_event_outbox.sql`(원장 항목은 건드리지 않음), 투영 DB는 파생 데이터라 폐기 가능
- 원본 DB 스키마 영향: V41 표 2개와 함수 1개, 트리거 3개

## 재검토 조건

- 원본 잔액 또는 30일 정산서 p95가 50 ms를 15분 넘게 초과(ADR-0103 조건 유지)하면 투영을 다시 판정
  - 선행: 같은 규모에서 outbox 트리거 쓰기 p50 비를 clean window(시작 load1 8 미만), 쌍 5개 이상, cell 순서 무작위로 재측정해 모든 쌍이 1.10 이하인지 확인
- 위 재측정이 성립하면 사전 등록의 충분 조건(현행 잔액 p95 20 ms 초과, 이번 측정 23.83 ms)이 이미 성립해 있으므로 도입 `✓`로 재결정
- 원장 항목 쓰기가 초당 1,184건(F5 측정 상한)을 넘는 판매자 규모로 커지면 relay 처리량과 12 partition 가정(Tc 200건/s 이상)을 다시 측정
- 투영 JVM 가동 직후 조회 p95가 20 ms를 넘는 시간(이번 측정 첫 3분, 최대 745 ms)이 운영 SLO에 걸리면 warm-up 절차를 도입 조건에 포함
- 최상위 판매자 항목이 40만 행(ADR-0103 4만 행의 10배)을 넘고 현행 읽기 p95가 50 ms를 넘으면 A1 대신 이 투영을 우선 후보로 재측정
