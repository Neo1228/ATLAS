# EXP-191: 알림·감사 Kafka consumer group과 inbox 중복 제거

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `알림 200건/s + 감사 300건/s(peak, 60초), 3배 burst 60초`, VU `없음(SQL 생성기, consumer thread 3~12)`, S/P `S2/P2`
- 상태: 사전 등록 commit(측정 시작 전 고정). 판정은 `결과`와 `판정` 절에서 `✓` 또는 `✗`로 기록
- 날짜: 2026-12-11
- 관련
  - 이슈 [#1252](https://github.com/Neo1228/ATLAS/issues/1252), 상위 [#1249](https://github.com/Neo1228/ATLAS/issues/1249)
  - [ADR-0102](../02-decisions/adr/ADR-0102-account-notification-outbox-and-audit-stream.md), [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [ADR-0143](../02-decisions/adr/ADR-0143-kafka-ha-and-buffer.md), [ADR-0163](../02-decisions/adr/ADR-0163-service-split-scoring-and-saga-pattern.md)
  - [EXP-113](EXP-113-account-notification-delivery-and-audit-stream.md), [EXP-061](EXP-061-event-log-fanout-and-replay.md)
  - 결정 기록: [ADR-0169](../02-decisions/adr/ADR-0169-notification-kafka-consumer-group.md)

## 문제

- 알림·감사 outbox 소비 주체는 같은 JVM의 worker(ADR-0102). 전달 지연과 provider 장애가 주문 경로 JVM과 CPU, heap, DB 연결을 공유
- ADR-0067 조건 1: consumer가 다른 서비스·DB 소속이라 DB 직접 읽기가 불가할 때 Kafka 기본 경로 승격을 재검토. 3 broker 구성에서 consumer 쪽 장애·중복 측정 이력 0건(#1249)
- 한 문장 문제: outbox 소비를 별도 JVM의 consumer group으로 옮기면 중복 효과 0건과 재분배 30초 이하를 지키면서 장애 영향 범위가 줄어드는가

## 가설과 사전 등록 판정 규칙

가정 수치는 모두 `✓ 결정(가정)`이며 실측으로 대체하고 어긋나면 결론을 바꿈

| ID | 가설 | 측정 | 판정 규칙(측정 전 고정) |
|---|---|---|---|
| H1 | 같은 이벤트를 2회 더 전달해도 효과는 1회 | 알림 이벤트 1,000건을 처리한 뒤 같은 payload를 topic에 2회 다시 발행(F5) | Mailpit 수신 메일 수 증가 0건, inbox `duplicate` 결과 2,000건. 0건 초과이면 ✗ |
| H2 | rebalance 중 중복 처리의 효과 중복 0건 | peak 중 consumer 1대 정상 종료와 consumer 1대 추가(F2) | 중복 메일 0건, 누락 0건. 0건 초과이면 ✗ |
| H3 | consumer `kill -9` 뒤 30초 안에 12 partition 전부 재배정, 누락 0건 | peak 중 consumer 1대 `kill -9`(F1, n=3) | 재배정 시간(kill → 미배정 partition 0) 30초 이하, 누락 0건. 중복 메일은 `처리 중이던 record 수` 이하(consumer thread당 1건)이면 허용 범위, 0건 초과는 수치로 보고하고 `중복 효과 0건` 기준은 ✗ |
| H4 | peak에서 전달 지연 p99 10초 이하, 누락 0건 | 알림 200건/s + 감사 300건/s, 60초, consumer JVM 3대(P2, n=2) | 전달 지연 p99(요청 시각 → Mailpit 도착) 10초 이하, run 종료 뒤 60초 안에 lag 0, 누락 0건. 초과이면 ✗ |
| H5 | 인스턴스 수 산식과 실측 Tc의 일치 | Tc = consumer 1대 단독 포화 처리량의 역수, 효율 e = (3대 포화 처리량)/(3 × 1대 포화 처리량) | 산식 `N ≥ T/(1/Tc × e)`의 3대 예측 처리량이 3대 실측과 ±20% 이내이면 산식 ✓. 가정 Tc 30 ms가 실측과 ±50% 넘게 다르면 가정 행을 실측으로 교체 |
| H6 | broker 1대 중지 시 효과 중복·누락 0건 | peak 중 `kafka-2` 60초 중지(F3, n=2) | 중복 메일 0건, 누락 0건, 복귀 뒤 lag 0까지 120초 이하. 초과이면 ✗ |
| H7 | poison message가 partition을 막지 않고 DLQ로 감 | 같은 key의 깨진 payload 5건을 정상 record 사이에 주입(F6, n=2) | DLQ 정확히 5건, 정상 record 전부 처리, 주입 뒤 lag 0 도달. DLQ record를 되돌리면 고친 뒤 1회 처리 |
| H8 | provider 지연 초과 시 누락 0건과 DLQ 복구 | Toxiproxy SMTP 응답 지연 8초(SMTP 읽기 timeout 3초 초과)를 30초 동안, 알림 100건/s(F4, n=2) | DLQ에 간 record를 모두 되돌린 뒤 누락 0건. 중복 메일 수는 측정해 보고(SMTP가 받은 뒤 응답이 늦어 client가 재시도하면 inbox가 막지 못하는 창) |
| H9 | 별도 JVM이 장애 영향 범위를 줄이고 처리량이 현행 DB worker 이상 | 같은 알림 200건/s 60초를 DB worker 경로와 Kafka 경로에서(n=2). 앱 JVM 대상 probe는 `GET /api/products` 20건/s | 처리량(알림/s)은 Kafka 경로 ≥ DB worker 경로, probe p99는 Kafka 경로 ≤ DB worker 경로, 앱 JVM `process_cpu_usage` 평균 Kafka 경로 ≤ DB worker 경로. 하나라도 어긋나면 그 항목 ✗ |

- 결론은 건수와 불변식, 시간 값은 맥락. 호스트 load average를 run마다 공변량으로 기록하고 load1 12 초과 구간은 오염 표시
- burst(peak의 3배, 알림 600건/s + 감사 900건/s, 60초) 1 run: lag 곡선과 종료 뒤 lag 0까지 시간을 기록. 판정은 120초 이하(`✓ 결정(가정)`, 재검토 조건: 실제 burst 관측)

## 트래픽 가정

| 항목 | 값 | 산식·근거 | 재검토 조건 |
|---|---|---|---|
| peak 주문 | 100건/s | #1249 공통 가정 | 측정된 peak 대 평균비 10배 초과 |
| 주문당 이벤트 | 알림 2 + 감사 3 | 이슈 #1252 | 이벤트 종류 추가 |
| peak 이벤트 | 알림 200건/s + 감사 300건/s = 500건/s | 100 × (2 + 3) | 위와 동일 |
| burst | peak의 3배 60초 | #1249 공통 가정 | 실제 burst 관측 |
| consumer 처리 시간 Tc | 30 ms(알림, 가정) | 이슈 #1252 | 실측 Tc가 가정과 ±50% 초과 차이 |
| partition 수 | 12 | #1249 공통 가정 | 실측 Tc 100건/s 미만 |
| 이벤트 크기 | 알림 약 190 B, 감사 약 600 B(JSON, 실측 후 대체) | payload 계약 | 실측 평균이 2배 초과 |

## 구성

- 서버 분리: 앱 JVM 2대(`application`, `application-2`, HTTP + relay), consumer JVM 3대(`consumer-1~3`, consumer group만), PostgreSQL 18.6 1대, Kafka KRaft 3 broker(partition 12, RF 3, `min.insync.replicas` 2), Mailpit(실제 SMTP), Toxiproxy(SMTP 앞단 지연 주입), 같은 앱 이미지의 역할 분리
- 데이터 소유: consumer JVM은 앱과 같은 PostgreSQL을 사용. 토큰 발급(`account_action_token`)과 계정 상태 확인이 account 데이터 소유 영역에 속해 별도 DB를 만들면 C1(데이터 소유권 분리) 없이 분산 transaction이 됨(ADR-0163). 따라서 분리 범위는 JVM과 consumer group
- 경로: outbox 행 → relay(앱 JVM) → `atlas.notification.events`(key accountId) → consumer group `atlas-notification-consumer` → inbox claim → 토큰 발급 + SMTP 전송 → inbox 완료 → offset commit. 감사: `domain_audit_event` → xmin 안전 cursor relay → `atlas.audit.events`(key aggregateId) → group `atlas-audit-consumer` → inbox 기록 → commit
- 실패 경로: 재시도 3회(처음 포함, backoff 1초에서 두 배, 상한 10초), 재시도해도 같은 실패(깨진 payload, 없는 계정, 모르는 schemaVersion)는 즉시 `<topic>.dlq`, 다른 consumer가 처리 중인 이벤트(inbox 임대 30초)는 2초 간격으로 기다림. `session.timeout.ms` 10초, `heartbeat.interval.ms` 3초, `CooperativeStickyAssignor`
- 기본값: relay와 consumer 모두 `atlas.notification.relay.enabled`, `atlas.notification.consumer.enabled` 기본 꺼짐. DB 알림 worker는 `atlas.account.notification.worker.enabled` 기본 켜짐
- 기준선: EV_PROFILES에서 consumer를 빼고 앱 JVM 2대에서 DB worker(배치 500, poll 100 ms)

## 방법

- 부하 생성: `load.sql`의 `ev_load`가 100 ms마다 한 묶음을 commit. outbox는 `AccountNotificationRepository.enqueue`와 같은 `INSERT ... ON CONFLICT`, 감사는 `domain_audit_event` 직접 INSERT
- 계수: 메일 수는 Mailpit API(`/api/v1/messages`)에서 수신 주소별로 직접 세고, 전달 지연은 `ev_account.requested_at`과 Mailpit 도착 시각의 차이
- 중복 정의: 한 수신 주소(계정마다 고유)가 받은 메일 수 − 1의 합. 누락: 기대 수 − 메일을 받은 수신 주소 수
- 부하 중 장애 주입: `docker kill -s KILL`(consumer), `docker stop kafka-2`, `docker stop consumer-3` / `docker start consumer-4`, Toxiproxy latency toxic
- 재분배 시간: `kafka-consumer-groups.sh --describe`를 0.5초 간격으로 폴링해 미배정 partition(`CONSUMER-ID` `-`) 수가 0이 될 때까지
- 환경 고정: `measure-lock.sh` 단독, 직전 `guard`, load average 기록, 시간 값은 맥락
- 실행 횟수: H3 n=3, H1 n=3, H4 n=2, H2·H6·H7·H8·H9 n=2, burst n=1

## 알려진 한계(측정 전)

- Mailpit은 실제 SMTP 서버이고 외부 메일 제공자의 지연 분포(p95 300 ms) 재현 0건. Toxiproxy로 지연만 주입
- 단일 호스트에서 JVM 5대와 Kafka 3 broker가 CPU를 나눠 씀. 절대 처리량이 아니라 상대 비교와 불변식이 결론
- inbox는 SMTP 전송과 같은 transaction이 아니어서 `SMTP가 받은 뒤 완료 기록 전 종료`와 `응답 지연 초과 뒤 재시도`에서 중복 메일이 가능. 이 창은 H3, H8에서 수치로 측정
- 감사 consumer의 효과는 inbox 기록 자체, 외부 sink 0건. 감사 쪽 Tc는 DB 쓰기 한 번의 비용

## 검증 상태

- 측정: 사전 등록 시점 0건, 결과 절은 측정 뒤 채움
- 구현: 단위·통합 테스트 `NotificationEventKafkaIntegrationTest`, `ModuleBoundaryTest` 등 구조 테스트
- 판정 기준: 위 `가설과 사전 등록 판정 규칙` 표가 정본이며 측정 뒤에는 바꾸지 않고 `결과`에서 ✓/✗만 기록
- 가정: Tc 30 ms, 이벤트 크기, burst 배율은 실측으로 대체
