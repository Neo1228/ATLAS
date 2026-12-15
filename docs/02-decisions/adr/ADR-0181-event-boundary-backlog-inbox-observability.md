# ADR-0181: 이벤트 경계 backlog와 inbox 관측성

- 상태: 채택
- 날짜: 2026-12-15
- 관련: [#1303](https://github.com/Neo1228/ATLAS/issues/1303), [ADR-0179](ADR-0179-eda-transition-preconditions-and-evidence.md), [ADR-0169](ADR-0169-notification-kafka-consumer-group.md), [ADR-0128](ADR-0128-outbox-autovacuum-and-partition-decision.md), [EXP-202](../../03-experiments/EXP-202-event-boundary-backlog-inbox-observability.md)
- 관련 결정: [D-274](../00-governance/decision-log.md)
- 관련 자료: [reference-register](../../00-governance/reference-register.md) REF-149, REF-150

## 문제

- ADR-0179 EDA 전환 재검토 조건 K2의 audit relay backlog 나이와 inbox lease 정체를 판단할 지표 0건
- `NotificationEventRelayScheduler`는 감사 relay 전송 건수와 실패만 노출하고 cursor 뒤 lag, 가장 오래된 이벤트 나이, xmin horizon 정체 미노출
- `NotificationEventConsumer`는 소비 결과 카운터만 노출하고 `event_inbox` CLAIMED, DONE, 만료 lease, 오래된 청구 나이 미노출
- 운영 화면과 경보에 Kafka relay 정지, 오래 열린 transaction, consumer 중단을 구분할 신호 0건

## 결정

1. **감사 relay backlog gauge**
   - `DomainAuditEventRepository`에 cursor 기준 `lagEvents`, `oldestLagSeconds`, xmin horizon 기준 `stalledSeconds` read-only query 추가
   - `NotificationEventRelayScheduler`가 relay 활성 시 `atlas.domain.audit.relay.lag_events`, `oldest_lag_seconds`, `stalled_seconds` gauge 등록
   - gauge는 Micrometer 샘플링 시점에 repository query를 실행하고, cursor 행이 없으면 시작 위치를 의미하는 0 xid와 0 UUID로 전체 backlog를 계산
2. **event inbox backlog gauge**
   - `EventInboxRepository`에 `claimedCount`, `doneCount`, `expiredLeaseCount(lease)`, `oldestClaimedAgeSeconds`, `oldestDoneAgeSeconds` 추가
   - `NotificationEventConsumer`가 consumer 활성 시 `atlas.event.inbox.claimed`, `done`, `expired_leases`, `oldest_claimed_age_seconds`, `oldest_done_age_seconds` gauge 등록
   - 만료 lease는 설정된 `atlas.notification.consumer.inbox-lease` 기준으로 판정
3. **운영 경보와 화면**
   - `AtlasAuditRelayBacklogOld`: `atlas_domain_audit_relay_oldest_lag_seconds > 300` for 10m, keep_firing_for 5m, severity page
   - `AtlasEventInboxExpiredLease`: `atlas_event_inbox_expired_leases > 0` for 5m, keep_firing_for 5m, severity warning
   - `atlas-incident-local` panel 13~16: 감사 lag, 감사 oldest와 stalled, inbox claimed, done, expired, inbox oldest claimed와 done
   - alert rule test 2건과 `NotificationEventKafkaIntegrationTest` backlog query·metric test 추가
4. **문서**
   - operations-guide의 Kafka relay와 consumer 신호 목록과 EDA 전환 신호 절에 새 metric, alert, panel 연결

## 외부 근거

- REF-149 Prometheus Alerting rules: `for`는 조건이 처음 active가 된 뒤 firing까지 기다리고 `keep_firing_for`는 마지막 조건 충족 뒤 지정 기간 firing을 유지해 flapping과 false resolution을 줄인다는 공식 동작 확인
- REF-150 Micrometer Gauges: gauge는 publish 시점의 instantaneous value만 전송하고 registry는 이름·tag 조합당 meter 하나만 유지한다는 공식 설명 확인
- 위 문서는 공식 설정·동작 근거이고 ATLAS 운영 임계값의 실증 대체 0건

## 대안과 trade-off

- Kafka exporter(`kafka_consumergroup_lag`)만 사용: topic 소비 지연은 보이지만 DB relay cursor, xmin horizon 정체, `event_inbox` lease 정체를 구분하지 못해 기각
- 매 scrape마다 전체 table count: append-only 감사 표와 inbox 표가 커질수록 비용 증가, cursor와 상태 조건으로 범위를 한정해 기각
- gauge를 주기적 scheduler cache로만 갱신: 갱신 실패 시 오래된 값과 gauge 부재가 생겨 Micrometer gauge 샘플링 방식으로 현재 DB 상태를 직접 읽게 결정
- alert를 lag 건수로만 발화: 이벤트 유입 속도에 따라 오탐이 커서 ADR-0179 K2 문구와 같은 가장 오래된 이벤트 나이 300초 기준으로 결정

## 결과

- 감사 relay lag, oldest lag, stalled seconds와 inbox claimed, done, expired lease, oldest claimed·done age가 Prometheus metric으로 노출
- Prometheus alert rule 2개와 promtool test, integration test 1개 method 추가
- Grafana panel 4개와 실제 캡처 4장으로 시나리오 상태 확인
- HTTP API, DB schema, migration 변경 0건

## 검증

- `NotificationEventKafkaIntegrationTest` 통과: backlog query 값과 gauge 등록 확인
- `observability/test-alert-rules.sh` 성공: 33 rules, 새 alert test 2개 포함
- `./gradlew clean check` 결과와 CI check는 EXP-202 및 PR 기록
- 실제 Grafana 캡처 4장은 EXP-202와 PR 본문에 연결

## 한계

- gauge query는 scrape 시점에 실행되어 감사·inbox 표가 매우 큰 운영 조건에서는 query 비용 측정 후 materialized view나 별도 counter 검토 대상
- 감사 relay gauge는 relay가 활성인 JVM에서만, inbox gauge는 consumer가 활성인 JVM에서만 등록
- 알림·감사 Kafka relay의 notification outbox pending과 oldest age는 relay 역할에서 별도 미노출, 기존 DB worker 지표 유지
- 캡처 시나리오는 seeding한 backlog 상태이며 Kafka broker 부하와 재분배 동시 측정 0건
