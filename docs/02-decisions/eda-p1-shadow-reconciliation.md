# EDA P1 shadow 대사와 경로별 승격 기준

- 상태: 관측 계약 구현, P1 shadow·장애 회차 검증 완료, 기본 경로 승격 0건(옵트인 유지)
- 날짜: 2026-12-17
- 관련: [#1361](https://github.com/Neo1228/ATLAS/issues/1361), [#1359](https://github.com/Neo1228/ATLAS/issues/1359), [ADR-0206](adr/ADR-0206-eda-transition-program-and-boundaries.md), [ADR-0167](adr/ADR-0167-settlement-projection-event-driven.md), [ADR-0168](adr/ADR-0168-catalog-search-read-model-event-sync.md), [ADR-0169](adr/ADR-0169-notification-kafka-consumer-group.md), [ADR-0187](adr/ADR-0187-eda-event-contract-dlq-replay-and-owner-reads.md), [ADR-0188](adr/ADR-0188-eda-polling-ordering-dlq-retry-and-schema-contracts.md)
- 정본 연결: [EDA 전환 배포 경계와 기준선](eda-transition-boundaries.md), [EDA 이벤트 계약 목록](eda-event-contracts.md), [도메인별 처리 순서와 조회 최신성](domain-ordering-and-freshness.md)

## 목적

- P1은 기존 이벤트 경로가 이미 가진 outbox, inbox, cursor, lease fencing, DLQ, version-gating을 저위험 pilot에서 검증하는 단계
- 경로별 shadow 대사 결과와 장애 시험 결과가 없으면 Kafka 기본 경로 비활성 유지
- 단일 전역 outbox와 공통 이벤트 추상화 금지, 소유 모듈별 저장소와 계약 시험 유지

## 경로별 shadow 대사

| 경로 | 원본과 shadow | 대사 기준 | mismatch 관측 | 승격과 rollback |
|---|---|---|---|---|
| 알림 | 동기 outbox worker와 Kafka relay, consumer | `(account_id, purpose)` outbox 행, payload의 `eventId`, `purpose`, `requestedAt`, 수신 계정 상태, SMTP 전송 결과 | 동일 eventId 중복 전달은 inbox `duplicate`, 발급 토큰과 목적지 불일치는 shadow dry-run 비교 실패로 기록 | Kafka consumer 활성화 시 동기 worker 비활성화. 이상 시 worker 재활성화와 consumer 중지 |
| 감사 | `domain_audit_event` cursor relay와 `domain-audit` inbox | `(tx_id, event_id)` cursor, 소비 inbox의 `(event_id)` 1건, 이벤트 수와 aggregateId | `atlas.domain.audit.relay.oldest_lag_seconds`, `atlas.event.inbox.expired_leases` | Kafka 기본 경로 승격 전 shadow 대사 0건과 inbox lease 시험 통과 필요 |
| 정산 투영 | 원장 항목과 `settlement_projection_entry`, CHECKSUM 대사 | `checksum(entryCount, signedAmountWon, entryHash)` 일치, 이벤트 없는 항목 0건 | `atlas.settlement.projection.checksum.drift`, `atlas.settlement.projection.drift_rows`, `atlas.settlement.entry.event.unevented_entries` | mismatch 1건 이상이면 투영 경로 승격 중지와 drift 원인 수정 후 shadow 재실행 |
| 상품 검색 | `product` 원본과 `product_search` 또는 OpenSearch, version-gated upsert | 같은 `productId`의 최고 version과 상태, 채널 가용성, 삭제, orphan 처리, `consistency.py` 스냅샷 비교 | `catalog.search.index.ignored`, `catalog.search.index.unreadable`, `catalog.search.index.dead_lettered`, `catalog.search.index.lag` p99 | 검색 읽기 모델은 옵트인 유지. shadow 불일치 0건과 전체 스캔 복구 검증 전에는 기본 경로 승격 금지 |
| 예약 이벤트 | `order_inventory_event` 로그와 소비자 cursor와 projection | `(tx_id, event_seq)` xmin-safe cursor, consumer group별 cursor, 격리 이벤트 수와 lease fencing | `atlas.order.inventory.event.relay.lag_events`, `atlas.order.inventory.event.relay.oldest_lag_seconds`, `atlas.order.inventory.event.relay.quarantined` | lease 만료와 fencing 시험, 중복, 역전, 재시작 시험 통과 전에는 소비자 기본 경로 승격 금지 |

## 관측 지표

| 지표 | 경로 | 의미 |
|---|---|---|
| `atlas.domain.audit.relay.oldest_lag_seconds` | 감사 | relay cursor 뒤 가장 오래된 감사 이벤트의 나이 |
| `atlas.settlement.entry.event.relay.oldest_lag_seconds` | 정산 원장 | relay cursor 뒤 가장 오래된 원장 항목 이벤트의 나이 |
| `atlas.order.inventory.event.relay.oldest_lag_seconds` | 예약 이벤트 | relay cursor 뒤 가장 오래된 예약 이벤트의 나이 |
| `atlas.catalog.change.relay.oldest_unpublished_age_seconds` | 상품 변경 | 아직 발행되지 않은 가장 오래된 변경 행의 나이 |
| `atlas.notification.relay.oldest_pending_age_seconds` | 알림 | Kafka relay를 기다리는 가장 오래된 알림 outbox 행의 나이 |
| `atlas.event.dlq.records` | DLQ | 허용 목록 DLQ topic에 보존 중인 record 수. `atlas.event-dlq.metrics.enabled=true`에서 수집 |
| `atlas.event.dlq.oldest_age_seconds` | DLQ | DLQ topic에서 가장 오래된 record의 나이 |
| `atlas.settlement.projection.drift_rows` | 정산 투영 | 대사 불일치가 남아 있는 구간 수 |
| `atlas.settlement.projection.lag`, `atlas.notification.consumer.end_to_end`, `catalog.search.index.lag` | 소비자 | 종단 지연과 투영 지연의 percentile histogram |
| `*_relay.published`, `*_relay.failed`, `*_dead_lettered` | relay, 소비자 | 처리량과 오류율 |

- 대시보드: `grafana/dashboards/atlas-eda-health.json`
- 경보: `AtlasEventRelayBacklogOld`, `AtlasEventDlqBacklogOld`, `AtlasAuditRelayBacklogOld`, `AtlasEventInboxExpiredLease`
- DLQ 지표 기본 비활성. 관측 JVM에서만 활성화, broker 장애 시에도 소비자와 HTTP 처리 경로 차단 0건

## 승격 판단 표

| 조건 | 행동 |
|---|---|
| shadow 불일치 0, poison, duplicate, 역전, 중단 시험 통과, lag p99 사전 등록 기준 이하 | 해당 경로만 Kafka 기본 경로 승격 후보 |
| shadow 불일치 1건 이상 | 승격 금지. 원인과 재현 조건을 기록하고 수정 후 shadow 재실행 |
| consumer lag p99 또는 relay oldest age가 기준 초과 10분 지속 | 승격 보류. consumer 수, partition, poll 크기를 측정 근거로 조정하거나 기존 경로 유지 |
| DLQ의 정상 계약 이벤트 적재 | 승격 금지. poison과 일시 장애 분리가 안 됐으면 retry·DLQ 정책 보완 |
| 승격 후 오류율, p95, 처리량이 기존 기준선을 유의하게 악화 | 즉시 rollback flag로 이전 경로 복귀하고 원인, 기간, 데이터 정합성 기록 |
| 경로 단순, projection 이득 미측정 | DB와 소비자 인프라 추가 없이 옵트인 유지 |

## 이번 변경 범위와 P1 검증 결과

- 구현
  - 경로별 oldest age gauge와 정산 drift row gauge 추가
  - DLQ record 수와 가장 오래된 record 나이 metric poller 추가. 기본 비활성
  - Grafana EDA health dashboard와 relay, DLQ 경보 추가
  - 기존 통합 시험에 새 gauge와 경계 query 검증 추가
- 검증 결과
  - 알림, 감사: duplicate 3,000, 역순 replay 1,000, consumer 중지, 재개, rebalance, broker pause, poison, DLQ replay에서 mismatch 0, 중복 0, 누락 0. DLQ record 5건과 DLQ oldest age 72초를 실제 Grafana 패널로 확인
  - 정산 투영: EXP-189 F1~F4 (duplicate 3,000, 역순 7,900, consumer 90초 중지, broker 120초 중지) 판매자 불일치 0·drift 0
  - 상품 검색: EXP-190 H4·H5 (duplicate 500, 역순 12,980, broker 55.6초 중지, indexer 중지) 저장소 불일치 0
  - 예약 이벤트: lease token fencing, publish 실패 cursor 유지, consumer cursor·group 독립성, 상태 전이당 event 1건 계약 시험 통과. 운영 consumer 기본 경로 0건
- 판정
  - 알림·감사, 정산 투영, 상품 검색, 예약 이벤트 모두 옵트인 유지. Kafka 기본 경로 승격 0건, production 기본값 변경 0건
  - 알림·감사: EXP-191 clean peak lag p99 10초 기준 초과, H9 미통과, burst 120초 초과 잔존
  - 정산 투영: ADR-0167 기본 경로 전환 검토 조건 미충족, 상품 검색: EXP-190 H2·H1 미통과, 예약 이벤트: 운영 consumer 미도입
- 상세 수치와 GUI 캡처: [EXP-230](../03-experiments/EXP-230-eda-p1-shadow-reconciliation.md)
