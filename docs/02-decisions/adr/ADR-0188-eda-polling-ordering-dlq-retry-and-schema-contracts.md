# ADR-0188: EDA polling 순서, DLQ replays, retry 경계와 schema 계약 재검토

- 상태: 채택
- 날짜: 2026-12-16
- 관련: [ADR-0179](ADR-0179-eda-transition-preconditions-and-evidence.md), [ADR-0181](ADR-0181-event-boundary-backlog-inbox-observability.md), [ADR-0187](ADR-0187-eda-event-contract-dlq-replay-and-owner-reads.md), [EDA 이벤트 계약 목록](../eda-event-contracts.md), [EXP-209](../../03-experiments/EXP-209-eda-research-gap-correction.md)
- 관련 결정: [D-281](../00-governance/decision-log.md)
- 외부 자료: REF-162~168

## 조사로 확인한 누락·모호함

1. **polling outbox의 순서 가정**: timestamp·sequence 정렬만으로는 동시에 시작한 transaction의 commit 순서를 보장하지 않는다. ATLAS의 정산·예약·감사 로그는 이미 `tx_id < pg_snapshot_xmin(pg_current_snapshot())`와 `(tx_id, event_seq)`를 쓰지만, 상품 변경·DLQ·문서 설명에는 이 구분이 일관되지 않았다.
2. **DLQ replay**: DLQ를 원본 partition이 아닌 key partitioner로 다시 보내면 keyless 이벤트의 순서가 달라질 수 있다. 운영자 조회 응답에는 record 시각이 없어 오래된 DLQ record를 판별할 정보가 부족했다.
3. **retry 경계**: malformed 레코드를 즉시 DLQ로 보내는 것은 맞지만, DB·broker 같은 일시 장애를 blocking retry로 기다리는 동안 partition이 멈춘다는 trade-off가 문서에 명시되지 않았다. 문제 레코드와 정상 레코드가 같은 batch에 있으면 batch 전체가 재시도될 수 있다.
4. **schema 계약의 실행 지점**: producer header를 붙이지만 consumer가 header와 payload의 `eventId`·`schemaVersion` 불일치를 검사하지 않았고, 이벤트별 semantic 규칙·호환 정책이 한 표에 없었다.
5. **rebalance 관측**: 상품 검색 consumer는 수동 KafkaConsumer로 partition을 재할당받아도 assigned/revoked 지표가 없었다. 정산·알림은 unique key/inbox로 멱등이지만 재분배 시 중복 처리와 checkpoint 경계를 문서에 명시할 필요가 있었다.

## 결정

1. **polling 순서 계약을 테이블별로 고정**
   - 정산·예약·감사 로그는 `pg_snapshot_xmin` 안전 horizon과 `(tx_id, event_seq)` cursor를 유지한다.
   - 상품 변경은 product `version` gated upsert와 claim 시 현재 product snapshot을 유지해 이벤트 순서 역전을 흡수한다.
   - 알림 outbox는 행을 전송 뒤 삭제하는 큐이며 같은 inbox eventId 중복 제거로 재전송을 흡수한다.
   - 새 outbox를 추가할 때 commit 순서가 필요한 이벤트는 xmin-safe `tx_id` cursor 또는 aggregate version 중 하나를 반드시 선택한다.
2. **DLQ replay 보존성과 관측성**
   - DLQ 발행은 원본 partition을 보존한다. DLQ topic은 원본 topic 이상의 partition 수를 운영 전제로 두고 replay도 `dlq-original-partition`을 사용한다. header가 없거나 유효하지 않으면 기존 key partitioner로 fallback한다.
   - 운영자 조회 응답에 DLQ record `timestamp`를 포함한다. 기존 dead-letter counter와 함께 오래된 record 판별에 사용한다.
   - DLQ는 종결 상태이며 자동 재발행하지 않는다. replay는 운영자 수동 호출이고, 깨진 payload를 그대로 다시 보내면 다시 DLQ로 간다는 한계를 유지한다.
3. **retry 전략**
   - malformed·schema 불일치는 non-transient로 분류해 즉시 DLQ, 일시 DB·broker 장애는 현재처럼 blocking retry로 같은 partition 순서를 보존한다. 이 선택은 partition 지연을 감수하는 대가이며, retry-topic 계층은 Kafka fanout·외부 소비자·partition 정체가 운영 측정으로 확인될 때 도입한다.
   - 소비자는 side effect durable 뒤 offset을 commit한다. inbox·unique ledger·version-gated upsert로 rebalance 중 중복을 흡수한다.
4. **schema 계약**
   - `EventEnvelopeHeaders`가 header가 존재할 때 payload eventId·schemaVersion과 일치하는지 소비 경계에서 검사한다. 과거 header 없는 레코드는 호환을 위해 수용하되, 새 producer는 단일 `EventBrokerPublishers` 경로에서 두 header를 항상 싣는다.
   - 이벤트별 key·멱등 키·순서·의미 규칙을 [EDA 이벤트 계약 목록](../eda-event-contracts.md)에 고정하고, 계약 시험을 CI에서 실행한다.
   - runtime schema registry는 외부 소비자 0명, 단일 JVM·단일 배포 전제에서 도입하지 않는다. 외부 소비자 또는 다른 언어 producer가 생기면 재검토한다.
5. **rebalance 관측**
   - 상품 검색 consumer에 partition assigned/revoked counter와 경고 로그를 추가한다.
   - 정산·알림 consumer는 offset commit 전에 durable 효과를 기록하고, rebalance 중 중복은 멱등 키로 흡수한다. 모든 consumer의 partition epoch를 DB에 저장하는 방식은 현재 단일 배포·내부 소비자 조건에서 비용이 크므로 도입하지 않는다.

## 근거

- SeatGeek outbox: 단일 outbox table 병목·lock contention, 별도 cleanup 필요성, Schema Registry와 CI schema 검증, WAL 직접 쓰기 대안
- Decodable/Gunnar Morling: polling outbox의 timestamp/sequence 정렬은 동시 트랜잭션 commit 순서와 다르며 message 유실·역전이 가능, `pg_logical`/CDC와 backfill의 동시 쓰기 문제
- Oskar Dudycz: PostgreSQL sequence는 commit 전에 발급되어 gap·out-of-order가 생기며 `xid8`과 `pg_snapshot_xmin`으로 visible horizon을 제한
- Factor House: retry-topic+DLQ, DLQ partition 수 유지와 원본 partition/key 보존, replay ordering loss·blind replay 위험, DLQ oldest age 모니터링
- Uber: retry topic 계층, DLQ terminal, offset commit은 conclusive outcome 뒤, 재시도 지연과 partition 순서 trade-off
- Grab: Kafka stream data contract의 syntactic·semantic 검증과 poison data 가시성
- HiZidan: rebalance를 ownership lease로 보고 durable effect 뒤 commit, fence·drain·checkpoint 필요

## 한계

- 외부 사례 대부분은 다른 조직의 Kafka·DB 규모와 팀 구조다. ATLAS 수치로 이식하지 않고 설계 누락 점검에만 사용했다.
- DLQ oldest-age alert와 retry-topic은 P1에서 metric poller(`atlas.event.dlq.oldest_age_seconds`, 기본 꺼짐)와 `AtlasEventDlqBacklogOld` 경보를 추가했다. retry-topic은 미구현이다. 운영 DLQ record timestamp는 API 응답과 Prometheus gauge로 확인한다.
- Kafka rebalance 부하 실험과 consumer group epoch fencing은 미구현·미측정이다.
- Schema Registry·Avro/Protobuf 전환은 하지 않았다. 현재 계약은 JSON + compile-time contract test + header 검증이다.
