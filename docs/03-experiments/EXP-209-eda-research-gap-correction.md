# EXP-209 EDA 사설 조사 기반 누락 점검과 보정 검증

- 상태: 검증 완료
- 날짜: 2026-12-16
- 관련: [ADR-0188](../02-decisions/adr/ADR-0188-eda-polling-ordering-dlq-retry-and-schema-contracts.md), [EDA 이벤트 계약 목록](../02-decisions/eda-event-contracts.md), [#1312](https://github.com/Neo1228/ATLAS/issues/1312)

## 문제 정의와 개선 전후

| 대상 | 개선 전 | 개선 후 | 검증 |
|---|---|---|---|
| DLQ replay | 원본 partition을 잃고 key partitioner로 재발행, 조회 timestamp 없음 | 원본 partition 보존, 조회 응답 timestamp 포함 | `EventDeadLetterOperatorServiceTest`, `EventDeadLetterOperatorSecurityTest` |
| schema 계약 | header와 payload 불일치를 소비 경계에서 검사하지 않음 | `EventEnvelopeHeaders`가 eventId·schemaVersion 일치 검사 | `EventEnvelopeHeadersTest`, consumer 계약 시험 |
| rebalance 관측 | 상품 consumer assigned/revoked 지표 없음 | rebalance counter·경고 로그 추가 | consumer 통합 시험 |
| retry 경계 | blocking retry의 partition 정체·DLQ trade-off 문서 부재 | ADR-0188과 계약 표에 한계·후속 조건 기록 | 문서 대조 |

## 조사 대상

| REF | 출처 | 이번 조사에서 확인한 내용 | ATLAS 반영 |
|---|---|---|---|
| REF-162 | SeatGeek, The Transactional Outbox Pattern | 단일 outbox table 병목·lock, 별도 cleanup 필요, Schema Registry와 CI schema 검증, `pg_logical_emit_message` 대안 | outbox housekeeping·schema 계약 실행 지점 명시 |
| REF-163 | Decodable, Revisiting the Outbox Pattern | polling의 sequence/timestamp는 동시 transaction commit 순서와 다름, outbox housekeeping, backfill 동시 쓰기, idempotency journal 크기 | 정산·예약·감사 xmin cursor를 계약으로 고정, 상품 version gated 유지 |
| REF-164 | Event-Driven.io, Postgres sequences issues | sequence gap·out-of-order, `xid8`·`pg_snapshot_xmin` visible horizon | 기존 xmin-safe cursor의 근거를 ADR·계약 표에 명시 |
| REF-165 | Factor House, Kafka DLQ patterns and pitfalls | retry-topic+DLQ, DLQ partition 수와 원본 partition/key 보존, replay ordering loss, oldest age 모니터링 | DLQ·replay partition 보존, 조회 응답 timestamp 추가, retry trade-off 명시 |
| REF-166 | Uber Engineering, Building Reliable Reprocessing and Dead Letter Queues | 재시도 queue 계층, batch blocking 방지, offset commit은 conclusive outcome 뒤, retry delay | blocking retry의 partition 정체 한계와 retry-topic 후속 조건 기록 |
| REF-167 | Grab Engineering, Kafka stream contracts with syntactic and semantic tests | syntactic·semantic contract, rogue producer, poison data 가시성·알림 | 이벤트 계약 목록, header-payload 일치 검증, 계약 시험 |
| REF-168 | HiZidan, Kafka Consumer Rebalance Safety for Stateful Workers | stateful consumer rebalance의 중복·순서·side effect 위험, durable commit·checkpoint·epoch | 상품 consumer rebalance counter·로그, 소비자 멱등 키 경계 문서화 |

## 보정과 검증

- `EventEnvelopeHeaders`: header가 있으면 payload `eventId`·`schemaVersion`과 일치하는지 검사. `EventEnvelopeHeadersTest` 통과.
- `EventDeadLetterPublisher`·`EventDeadLetterOperatorService`: DLQ 발행과 replay가 원본 partition을 보존하고, 조회 응답에 record timestamp를 포함. `EventDeadLetterOperatorServiceTest`, `EventDeadLetterOperatorSecurityTest` 통과.
- `ProductChangeEventConsumer`: partition assigned/revoked counter와 경고 로그 추가. 기존 version-gated upsert와 orphan 정리 유지.
- `SettlementEntryEventConsumer`: payload `eventId` 필수와 header-payload 일치 검증 추가. `SettlementEntryEventConsumerTest` 통과.
- `NotificationEventConsumer`: notification·audit record의 header-payload 일치 검증 추가.
- `EventBrokerPublishersEnvelopeTest`, `ServiceLayerBoundaryTest`, `ModularDataOwnershipTest`, `ModuleBoundaryTest` 통과.
- `scripts/coupling-audit.py sql`: application 교차 소유 read 2(ADR-0141 허용), write 1 유지.

## 한계

- 이번 조사는 코드·문서·계약 시험 보정이며 새 Kafka 부하·재분배 실험은 하지 않았다.
- DLQ oldest-age Prometheus gauge와 retry-topic은 후속이다.
- 외부 블로그 수치는 각 회사 환경의 경험이며 ATLAS 성능 한계로 인용하지 않는다.
