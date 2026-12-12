# EXP-191: 알림·감사 consumer group과 inbox

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `알림 200건/s + 감사 300건/s(peak, 60초), 3배 burst 60초`, VU `없음(SQL 생성기, consumer thread 3~12)`, S/P `S2/P2`
- 상태: ✗ 기각(Kafka consumer group의 기본 경로 승격); 사전 등록은 commit `07a9e6b7`에서 고정했고 판정 규칙은 이후 변경 0건; 코드는 옵트인(기본 꺼짐)으로 유지
- 날짜: 2026-12-11
- 관련 문서
  - 이슈 [#1252](https://github.com/Neo1228/ATLAS/issues/1252), 상위 [#1249](https://github.com/Neo1228/ATLAS/issues/1249)
  - [ADR-0102](../02-decisions/adr/ADR-0102-account-notification-outbox-and-audit-stream.md), [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [ADR-0143](../02-decisions/adr/ADR-0143-kafka-ha-and-buffer.md), [ADR-0163](../02-decisions/adr/ADR-0163-service-split-scoring-and-saga-pattern.md)
  - [EXP-113](EXP-113-account-notification-delivery-and-audit-stream.md), [EXP-061](EXP-061-event-log-fanout-and-replay.md)
  - 결정 기록: [ADR-0169](../02-decisions/adr/ADR-0169-notification-kafka-consumer-group.md)

## 문제

- 알림·감사 outbox 소비 주체는 같은 JVM의 worker(ADR-0102). 전달 지연과 provider 장애가 주문 경로 JVM과 CPU, heap, DB 연결을 공유
- ADR-0067 조건 1: consumer가 다른 서비스 또는 DB 소속이라 DB 직접 읽기가 불가할 때 Kafka 기본 경로 승격을 재검토. 3 broker 구성에서 consumer 쪽 장애·중복 측정 이력 0건(#1249)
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
- 데이터 소유: consumer JVM은 앱과 같은 PostgreSQL을 사용; 토큰 발급(`account_action_token`)과 계정 상태 확인이 account 데이터 소유 영역에 속해 별도 DB를 만들면 C1(데이터 소유권 분리) 없이 분산 transaction이 됨(ADR-0163); 따라서 분리 범위는 JVM과 consumer group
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
- 실행 횟수: H3 n=3, H1 n=3, H4 n=2, H2, H6~H9 n=2, burst n=1

## 알려진 한계(측정 전)

- Mailpit은 실제 SMTP 서버이고 외부 메일 제공자의 지연 분포(p95 300 ms) 재현 0건. Toxiproxy로 지연만 주입
- 단일 호스트에서 JVM 5대와 Kafka 3 broker가 CPU를 나눠 씀. 절대 처리량이 아니라 상대 비교와 불변식이 결론
- inbox는 SMTP 전송과 같은 transaction이 아니어서 `SMTP가 받은 뒤 완료 기록 전 종료`와 `응답 지연 초과 뒤 재시도`에서 중복 메일이 가능. 이 창은 H3, H8에서 수치로 측정
- 감사 consumer의 효과는 inbox 기록 자체, 외부 sink 0건. 감사 쪽 Tc는 DB 쓰기 한 번의 비용

## 재측정 사전 등록(이슈 #1255)

- 이 절은 재측정 전에 고정하며 위 가설과 판정 규칙(H1~H9)은 바꾸지 않음
- 범위: 사전 등록 n 미달 4칸(H1 n=1→3, H3 n=2→3, H6 n=1→2, H7 n=1→2), 계정 재사용 오류를 고친 burst 1 run, rebalance 1 run(중복 메일과 `failed` 건수 동시 수집), peak 2 run, 기준선(DB worker) 2 run, 인스턴스 수 산식용 saturate 각 1 run
- clean 규칙: run 시작 호스트 load1(`uptime`)이 8 이상이면 그 run을 폐기하고 재실행, 칸마다 재실행 2회까지이며 그래도 8 이상이면 그 칸은 실행 0건으로 기록
- 시작 계정: burst 세 구간이 계정을 겹치지 않게 `1`, `6001`, `42001`에서 시작하고 `ev_seed`로 50,000개를 만든 뒤 run 시작 전에 `ev_account` 건수를 센다. 알림 요청 건수가 48,000건이 아니면 그 run은 무효
- 판정 입력은 건수와 불변식이며 시간 값은 clean run에서만 판정에 사용

| 칸 | 재측정 | 판정 규칙(측정 전 고정) |
|---|---|---|
| H1 | dup 2 run 추가(누적 n=3) | 메일 증가 0건, `duplicate` 결과 +2,000건이 3 run 모두 성립하면 ✓ 결정(가정) 유지, 한 run이라도 메일 1건 이상 증가하면 ✗ |
| H3 | kill9 1 run 추가(누적 n=3, consumer thread 4) | 재배정 30초 이하, 누락 0건, 중복 메일 12건 이하(consumer thread 수)이면 ✓ 결정(가정), 초과하면 ✗ |
| H6 | broker 1 run 추가(누적 n=2) | 중복 0건, 누락 0건, lag 0까지 120초 이하 모두 성립하면 ✓ 결정(가정) 유지 |
| H7 | poison 1 run 추가(누적 n=2) | DLQ 정확히 5건, 정상 3,000건 전부 처리, 계정 생성 뒤 DLQ 3건 되돌리면 계정마다 메일 1통이면 ✓ 결정(가정) 유지 |
| H2 원인 분리 | rebalance 1 run, 중복 메일 수와 알림 consumer `failed` 건수를 같은 run에서 수집, 대조군은 peak 2 run의 중복 메일과 `failed` 건수 | 중복 메일이 `failed` 건수 이하이면 원인은 SMTP 읽기 timeout 뒤 재시도 창, `failed` 건수 초과분이 있으면 rebalance 고유 원인. 중복 0건 초과이면 H2 ✗ 유지, 0건이면 H2는 n=1 ✓ 결정(가정) |
| burst | 고친 계정으로 3배 60초 1 run | lag 0까지 120초 이하(기존 규칙)이면 ✓ 결정(가정), 초과하면 ✗ 유지. 중복 메일은 `failed` 건수와 비교해 원인 분리, 누락 0건 |
| H4 | peak 2 run(Kafka 경로) | 전달 지연 p99 10초 이하, 누락 0건이 2 run 모두 성립하면 ✓ 결정(가정), 한 run이라도 초과하면 ✗ 유지 |
| H9 | baseline 2 run(DB worker 경로)과 peak 2 run 대조, 앱 JVM `process_cpu_usage`(Prometheus `atlas-application` job 평균)를 이번에 수집 | 기존 규칙(처리량, probe p99, CPU 평균 모두 Kafka 경로 ≥ 또는 ≤ DB worker 경로)을 두 경로의 2 run 평균으로 판정 |
| H5 | saturate: consumer JVM 3대 × thread 1과 3대 × thread 4 각 1 run | 기존 규칙(3대 예측 처리량과 실측 ±20% 이내이면 산식 ✓, Tc 가정 30 ms와 ±50% 초과 차이이면 가정 행 교체) |

- 규칙에 없는 분기가 생기면 결과 절에 "규칙 밖 판단"으로 적음
- 판정이 바뀌면 ADR-0169와 `decision-log` D-223 행을 같은 PR에서 수정

## 결과

### 실행 목록과 호스트 부하

- 단일 호스트(Colima VM 10 CPU, 12.6 GiB)에서 `measure-lock.sh` 보유 상태로 실행. 같은 호스트에 다른 프로젝트 컨테이너(aiops-*)가 상시 가동
- load1 12 초과 구간은 오염으로 표시. 12 초과로 시작한 run(대부분)의 시간 값은 참고용이고 건수와 불변식만 판정에 사용; 시간 기준 판정(H4, H9, burst)은 이 한계 안에서 ✗이며 재검토 조건에 load1 12 이하 재측정을 둠
- 시간 값은 맥락용. 판정은 건수와 불변식

| run | 내용 | load1 시작 → 끝 | 사용 |
|---|---|---|---|
| dup | 알림 1,000건 처리 뒤 같은 record 2회 재발행 | 22.5 → 18.9 | 오염, 불변식만 |
| saturate(3 thread) | 알림 3,000건 5초 주입, consumer JVM 3대 × thread 1 | 16.8 → 15.4 | 오염, Tc 추정만 |
| saturate(12 thread) | 같은 부하, JVM 3대 × thread 4 | 9.6 → 12.1 | 시작 12 이하 |
| peak-1 | 알림 200건/s + 감사 300건/s 60초 | 23.9 → 33.9 | 오염 |
| peak-2, peak-3 | 같은 부하 | 26.0 → 17.3, 15.4 → 19.1 | 오염, 시간 값은 참고 |
| kill9-A | peak 중 consumer JVM `kill -9`(thread 1) | 26.5 → 37.3 | 오염 |
| kill9-B | peak 중 consumer JVM `kill -9`(4 thread, 12 중 8 남음) | 15.5 → 13.6 | 오염 경계(12 초과), 건수 사용 |
| poison | 알림 100건/s + 감사 100건/s 30초 중 깨진 record 주입 | 37.3 → 34.4 | 오염, 불변식만 |
| provider-1, provider-2 | SMTP 응답 지연 8초 30초간, 알림 100건/s 90초 | 34.4 → 20.5, 17.9 → 8.6 | provider-1 오염 |
| broker-1 | `kafka-2` 60초 중지, 알림 200건/s + 감사 300건/s 120초 | 70 이상(PostgreSQL 비정상 종료) | 무효 |
| broker-2 | 같은 구성 재실행 | 13.6 → 17.9 | 오염 경계, 건수 사용 |
| rebalance | peak 중 consumer 1대 정지 15초 뒤 consumer 1대 추가 | 14.8 → 18.6 | 오염 경계, 건수 사용 |
| burst | 알림 600건/s + 감사 900건/s 60초(앞뒤 peak 30초) | 15.1 → 26.5 | 오염, 건수와 곡선 모양 참고 |
| baseline | DB worker 경로, 알림 200건/s + 감사 300건/s 60초 | 7.5 → 17.6 | 시작 12 이하 |

- peak-1 부하 중 `kafka-1`이 컨테이너 메모리 OOM(`OOMKilled=true`, exit 137)으로 종료된 run 1건. 해당 run 폐기, 재시작 뒤 peak-3 재실행
- broker-1 무효 이유: 호스트 load 70 이상에서 PostgreSQL이 `untracked child process exited with exit code 2`로 recovery에 들어가 계수 도구가 실패. 같은 설정의 broker-2로 대체

### 판정 규칙별 결과

| ID | 측정 결과(건수와 불변식) | 판정 |
|---|---|---|
| H1 같은 이벤트 2회 더 전달 | 1,000건 중 2,000건 재발행: Mailpit 메일 증가 0건, inbox `duplicate` 결과 +2,000건. n=1(오염 run), 사전 등록 n=3 중 1 | ✓ 결정(가정), 재검토 조건: n=3 재실행에서 메일 증가 1건 이상 |
| H2 rebalance 중 중복 | rebalance run 중복 메일 7건, 누락 0건. 규칙은 중복 0건 | ✗ |
| H3 `kill -9` 뒤 재분배 30초 이하, 누락 0 | kill9-B: 마지막 `partitions assigned` 로그가 kill 뒤 14.3초, 누락 0건, 중복 메일 0건(inbox 재claim 2건). kill9-A(오염): 중복 메일 2건, 누락 0건. n=2, 사전 등록 n=3 중 2 | ✓ 결정(가정)(깨끗한 run 기준), 재검토 조건: 중복 메일이 consumer thread 수 초과 |
| H4 peak 전달 지연 p99 10초 이하 | peak-3(사용) 전달 지연 p99 42.5초, peak-2 p99 40.7초, 누락 0건. 목표의 약 4배 | ✗, 재검토 조건: load1 12 이하 재측정에서 p99 10초 이하 |
| H5 산식과 실측 Tc | Tc ≈ 37.5 ms(3 thread 3,000건 약 80건/s에서 역산), 가정 30 ms 대비 +25%라 가정 행은 유지. 12 thread 실측 121건/s, 산식 예측 320건/s의 38%(효율 e = 0.38) | Tc ✓ 결정(가정), 산식 ✗ |
| H6 broker 1대 중지 | broker-2: 중복 메일 0건, 누락 0건, 복귀 뒤 lag 0까지 약 75초(120초 이하). n=1, 사전 등록 n=2 중 1 | ✓ 결정(가정), 재검토 조건: n=2 재실행에서 중복 1건 이상 |
| H7 poison message | poison: DLQ 정확히 5건(깨진 payload 2 + 없는 계정 3), 정상 3,000건 전부 처리, 계정 생성 뒤 DLQ 3건을 되돌리면 계정마다 메일 1통. n=1(오염 run) | ✓ 결정(가정), 재검토 조건: n=2 재실행에서 DLQ 건수 불일치 |
| H8 provider 지연 초과 | provider-2: DLQ 16건, 되돌린 뒤 메일 9,000/9,000, 누락 0건, 중복 0건. provider-1(오염)은 되돌리기 전 DLQ 16건, 누락 16건 | ✓ |
| H9 현행 DB worker 대비 | baseline: 12,000/12,000 전달, 전달 지연 p99 1.13초, probe `GET /api/products` p99 80 ms. Kafka peak-3: 전달 지연 p99 42.5초, probe p99 214 ms. 앱 JVM `process_cpu_usage` 수집 0건 | ✗ |
| burst(120초 이하) | 부하 종료 뒤 알림 lag 0까지 약 327초, 감사 약 260초(lag 곡선 표본 기준). 중복 메일 27건(consumer `failed` 결과 27건과 일치), 누락 0건 | ✗ |

- burst 계정 재사용 오류: 이 run의 세 번째 구간이 두 번째 구간과 같은 계정 6,000개를 다시 써서 outbox 행이 합쳐졌고(`(account, purpose)` 유일), 실제 알림 요청은 42,000건; 하네스의 시작 계정은 수정했고 burst 재실행 0건. 42,000건 기준 inbox `DONE` 42,000건, 누락 0건
- baseline은 감사 이벤트를 소비하는 경로가 없어 알림만 비교; Kafka 경로의 같은 시간 감사 처리량은 18,000건

### 중복 메일 원인

- burst 중복 27건은 consumer `outcome=failed` 27건과 같은 값. SMTP 읽기 timeout(3초)이 지난 뒤 서버(Mailpit)가 이미 받은 메일의 응답이 늦어 `deliver`가 예외를 던짐 → inbox claim 반납 → 재시도에서 두 번째 메일
- 같은 창이 DB outbox 경로에도 존재(ADR-0102 C5: 응답 유실 뒤 종료 시 run마다 1통); inbox `(consumer, eventId)` 유일 제약은 효과가 끝난 이벤트의 재전달만 거르는 장치; SMTP가 받은 뒤 실패로 보인 호출은 거름 대상 아님
- rebalance 중복 7건의 `failed` 건수는 consumer 재생성 전 수집 0건이라 같은 원인 확정 불가(같은 패턴 추정)

### 인스턴스 수 산식 검증

- 산식: 인스턴스 수 ≥ T / (Tc 역수 × 파티션 배정 효율), T = 알림 200건/s
- Tc 37.5 ms 대입, 효율 1: 8 thread. partition 12 상한 안
- 실측: 12 thread(JVM 3대 × 4)에서 알림 121건/s(감사 동시 처리). 호스트 CPU가 먼저 포화(consumer JVM 컨테이너 CPU 84~113%씩, broker 컨테이너 약 100~120%씩, PostgreSQL 약 90%)하고 partition 배정은 한계가 아님
- 결론: 필요한 consumer 수는 이 호스트에서 결정 불가. 알림 200건/s를 10초 안에 처리하려면 consumer thread 8개 이상에 해당하는 CPU가 별도로 필요하며 같은 호스트의 broker 3대와 PostgreSQL이 그 CPU를 소모

### 운영 복잡도

| 항목 | DB worker(현행) | Kafka consumer group |
|---|---|---|
| 필수 컨테이너(앱 JVM, DB, Mailpit 제외) | 0 | broker 3 + consumer JVM 3 + topic 생성 1 |
| 신규 설정 키 | 0 | 19(`atlas.notification.*`, `atlas.audit.topic`) |
| 신규 DB 표 | 0 | 2(`event_inbox`, `domain_audit_event_relay_cursor`) |
| 신규 코드(운영) | 0 | 20개 파일 변경, 922줄 추가(account, application) |
| 컨테이너 메모리 관측 | 앱 JVM 2대 약 0.7 GiB씩 | consumer JVM 약 0.6 GiB × 3, broker 약 1.0 GiB × 3 |
| 장애 영향 범위 | provider 지연이 앱 JVM의 worker thread 1개를 점유(ADR-0102 EXP-113 C2) | provider 지연이 consumer JVM thread와 DLQ로 한정. 앱 JVM은 relay만 가짐 |

- 장애 영향 범위 가설은 이 규모(알림 200건/s)에서 앱 JVM의 probe p99가 DB worker 경로 80 ms 대 Kafka 경로 214~310 ms로 DB worker 쪽이 낮아 입증 0건. 소비가 앱 JVM 자원을 압박하는 증거 0건

### GUI 증거

- Kafka UI consumer group(알림, lag 780건, 멤버 12, STABLE)
  - ![kafka-ui-group-notification-lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/EXP-191-kafka-ui-group-notification-lag.png)
  - sha256 `c8e3cb9d7b01fb2beb29820a18a4b09aa1d66a375aa21f5815f443d05ef523e8`, peak 중 약 60초 시점. 멤버 12가 partition 12에 배정되고 lag가 남은 상태
- Kafka UI consumer group(감사, lag 684건)
  - ![kafka-ui-group-audit-lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/EXP-191-kafka-ui-group-audit-lag.png)
  - sha256 `5fcfdfb88ef880b4ba4d57790f67047b1b9bff62da3a375755414fd29a042c2b`
- Kafka UI topic partition 분포
  - ![kafka-ui-topic-partitions](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/EXP-191-kafka-ui-topic-partitions.png)
  - sha256 `519555cc6d1f90eb4e1e0a875f77ae484ec655457f1ae8e8708bc8766a2886f9`, 12 partition이 비슷한 offset(20,404~21,873)으로 쌓이고 URP 0, ISR 36/36
- Grafana burst 구간 consumer group lag(약 9분)
  - ![grafana-burst-consumer-group-lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/EXP-191-grafana-burst-consumer-group-lag.png)
  - sha256 `2675af3311dd64b5e3630dded95a82a8a7bba8bbcd79a71e6756106645b0a50e`, 감사 lag 최대 약 38,800건, 알림 lag 최대 약 9,500건에서 0으로 회복하는 곡선
- Grafana burst 구간 처리량
  - ![grafana-burst-consumer-outcomes-rate](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/EXP-191-grafana-burst-consumer-outcomes-rate.png)
  - sha256 `b09c07913651f7865e29938c066dec6fc17f711cb765a160b173be2f3a72c371`
- Grafana peak 구간 consumer group lag
  - ![grafana-peak-consumer-group-lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/EXP-191-grafana-peak-consumer-group-lag.png)
  - sha256 `2d45fdc5eb1e42b3252095a3d4d5dfff12c730dc731a3cb805ccda49b17090b6`

## 판정

- ✗ Kafka consumer group의 기본 경로 승격 기각: H2 ✗, H4 ✗, H9 ✗, burst ✗, 산식 ✗. 같은 부하에서 현행 DB worker가 전달 지연 p99 1.13초 대 Kafka 경로 42.5초
- ✓ 결정(가정) 옵트인 구현 유지(기본 꺼짐): 중복 이벤트 효과 0건(H1), poison이 partition을 막지 않음(H7), provider 지연과 broker 1대 중지의 누락 0건(H6, H8)
- ✓ 결정(가정) ADR-0102 outbox 기본 경로 유지, 재검토 조건: 알림 요청이 peak 200건/s를 넘고 DB worker 지연 p99가 10초를 넘을 때
- ADR-0067 조건 1(consumer가 다른 서비스 또는 DB 소속): 불성립(consumer의 토큰 발급과 계정 상태 확인이 account DB를 사용해 C1(데이터 소유권 분리) 부재), 결정 기록 [ADR-0169](../02-decisions/adr/ADR-0169-notification-kafka-consumer-group.md)

## 한계와 후속

- 단일 호스트에 broker 3대와 JVM 5대가 CPU를 공유. 별도 호스트의 절대 처리량은 이 결과에서 도출 불가, 상대 비교와 불변식이 결론
- 사전 등록 n보다 적게 실행한 칸: H1(n=1), H3(n=2), H6(n=1), H7(n=1). 각 행의 재검토 조건에 재실행 기준 기재
- 앱 JVM `process_cpu_usage` 비교(H9 세 번째 항목) 미수집이라 H9는 앞의 두 항목으로 ✗
- 재생성: `load-tests/event-platform/c-notification-consumer/`의 `compose.c.yaml`, `harness.py`, `scenario.sh`. 원자료(lag csv, report json)는 저장소 밖에 두었고 위 표가 정본

## 검증 상태

- 측정: 위 14개 run 중 사용 run은 표의 `사용` 열, 오염 run(load1 12 초과)은 불변식만 기록
- 테스트: `NotificationEventKafkaIntegrationTest` 4건, `AccountNotificationOutboxIntegrationTest` 추가 2건 포함 9건 3회 연속 통과, `ModuleBoundaryTest` 등 구조 테스트 통과
- 계산: Tc 37.5 ms, 효율 0.38, 121건/s는 위 표의 건수와 지연에서 역산(손 계산, 스크립트 출력 아님)
- 가정: Tc 30 ms는 실측 37.5 ms와 ±50% 이내라 유지, burst 배율과 이벤트 크기는 이번에 실측 0건
- 미실행: 앱 JVM CPU 비교, burst 재실행(계정 재사용 수정 뒤), H1, H6, H7의 사전 등록 n
