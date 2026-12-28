# EXP-191: 알림·감사 consumer group과 inbox

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `알림 200건/s + 감사 300건/s(peak, 60초), 3배 burst 60초`, VU `없음(SQL 생성기, consumer thread 3~12)`, S/P `S2/P2`
- 상태: ✗ 기각(Kafka consumer group의 기본 경로 승격); 사전 등록은 commit `07a9e6b7`에서 고정했고 판정 규칙은 이후 변경 0건; 코드는 옵트인(기본 꺼짐)으로 유지; 이슈 #1255 clean 창 재측정에서 H2만 ✗ → ✓ 결정(가정), 나머지 ✗ 유지; 이슈 #1257 재실행 3차(같은 도착률 DB worker baseline, thread 3, 6, 12 saturate)에서 승격 재논의 조건 불충족, 산식 선형성 ✗(2차 ✓ 정정); 이슈 #1259 재실행 4차(1창)에서 출하 기본값(batch 20, poll 1초) DB worker는 μ 31.8~33.4건/s, ρ 4.1로 알림 130건/s 처리 불가, 감사 제외 Kafka run은 게이트 폐기로 실행 0건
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
- 데이터 소유: consumer JVM은 앱과 같은 PostgreSQL을 사용; 토큰 발급(`account_action_token`)과 계정 상태 확인이 account 데이터 소유 영역에 속해 별도 DB를 만들면 C1(데이터 소유권 분리) 없이 분산 transaction으로 전환(ADR-0163); 따라서 분리 범위는 JVM과 consumer group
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
- 단일 호스트에서 JVM 5대와 Kafka 3 broker가 CPU를 분할 사용. 절대 처리량이 아니라 상대 비교와 불변식이 결론
- inbox는 SMTP 전송과 같은 transaction이 아니어서 `SMTP가 받은 뒤 완료 기록 전 종료`와 `응답 지연 초과 뒤 재시도`에서 중복 메일이 가능. 이 창은 H3, H8에서 수치로 측정
- 감사 consumer의 효과는 inbox 기록 자체, 외부 sink 0건. 감사 쪽 Tc는 DB 쓰기 한 번의 비용

## 재측정 사전 등록(이슈 #1255)

- 이 절은 재측정 전에 고정, 위 가설과 판정 규칙(H1~H9)은 변경 0건
- 범위: 사전 등록 n 미달 4칸(H1 n=1→3, H3 n=2→3, H6 n=1→2, H7 n=1→2), 계정 재사용 오류를 고친 burst 1 run, rebalance 1 run(중복 메일과 `failed` 건수 동시 수집), peak 2 run, 기준선(DB worker) 2 run, 인스턴스 수 산식용 saturate 각 1 run
- clean 규칙: run 시작 호스트 load1(`uptime`)이 8 이상이면 그 run을 폐기하고 재실행, 칸마다 재실행 2회까지이며 그래도 8 이상이면 그 칸은 실행 0건으로 기록
- 시작 계정: burst 세 구간이 계정을 겹치지 않게 `1`, `6001`, `42001`에서 시작하고 `ev_seed`로 50,000개 생성, run 시작 전 `ev_account` 건수 확인, 알림 요청 건수가 48,000건이 아니면 그 run은 무효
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

- 규칙에 없는 분기는 결과 절에 "규칙 밖 판단"으로 기록
- 판정이 바뀌면 ADR-0169와 `decision-log` D-223 행을 같은 PR에서 수정

## 결과

### 실행 목록과 호스트 부하

- 단일 호스트(Colima VM 10 CPU, 12.6 GiB)에서 `measure-lock.sh` 보유 상태로 실행. 같은 호스트에 다른 프로젝트 컨테이너(aiops-*)가 상시 가동
- load1 12 초과 구간은 오염으로 표시. 12 초과로 시작한 run(대부분)의 시간 값은 참고용이고 건수와 불변식만 판정에 사용; 시간 기준 판정(H4, H9, burst)은 이 한계 안에서 ✗이며 재검토 조건에 load1 12 이하 재측정을 명시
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

## 재측정 결과(이슈 #1255)

- 같은 앱 이미지(`f755af03`), 같은 하네스로 clean 창에서 실행; 판정 규칙은 위 사전 등록 그대로
- 호스트 load1 시작 값은 사용 run 전부 8 미만(7.27~7.99), 폐기 run 11건은 시작 load1 9.10~17.52
- 폐기 run: dup 3건(11.06, 13.57, 9.10), rebalance 1건(10.03), burst 1건(17.43), broker 1건(15.19), peak 1건(11.85), saturate(thread 1) 4건(11.29, 13.11, 17.52, 12.83)
- 규칙 밖 판단: peak-2는 호스트 load1 7.80(8 미만)이지만 VM load1이 8.72로 시작해 사용하고 표에 표시, peak-1(VM 2.17)만으로도 H4 판정 동일
- run 사이 Mailpit, inbox, outbox는 `reset`으로 초기화; stack 기동 직후 첫 run인 dup-1만 JVM warmup 구간 포함

| run | 내용 | 호스트 load1 시작 | VM load1 시작 | 결과 |
|---|---|---|---|---|
| dup-1, dup-2 | 알림 1,000건 처리 뒤 같은 record 2회 재발행 | 7.91, 7.43 | 3.05, 2.50 | 두 run 모두 메일 증가 0건, `duplicate` +2,000건 |
| kill9-3 | peak 중 consumer JVM `kill -9`(thread 4) | 7.58 | 2.85 | 마지막 `partitions assigned` 로그 kill 뒤 12.3초, 누락 0건, 중복 메일 2건, inbox 재claim 4건 |
| rebalance | peak 중 consumer 1대 정지 15초 뒤 1대 추가 | 7.65 | 2.79 | 중복 메일 0건, `failed` 0건, 누락 0건 |
| poison-2 | 알림 100건/s + 감사 100건/s 30초 중 깨진 record 주입 | 7.27 | 4.60 | DLQ 추가 5건, 정상 3,000건 처리, DLQ 3건 되돌린 뒤 계정마다 메일 1통(총 3,003통), `failed` 3건(없는 계정 재시도) |
| broker-2 | `kafka-2` 60초 중지, 알림 200건/s + 감사 300건/s 120초 | 7.98 | 7.44 | 메일 24,000/24,000, 중복 0건, 누락 0건, 복귀 뒤 lag 0까지 52.6초, 전달 지연 p99 11.3초 |
| burst-1 | 3배 burst(알림 600건/s + 감사 900건/s 60초, 앞뒤 peak 30초) | 7.92 | 2.49 | 알림 요청 48,000건, 메일 48,000/48,000, 중복 0건, 누락 0건, `failed` 0건 |
| peak-1, peak-2 | Kafka 경로 알림 200건/s + 감사 300건/s 60초 | 7.99, 7.80 | 2.17, 8.72 | 12,000/12,000 전달, 누락 0건, 전달 지연 p99 61.6초와 60.4초 |
| baseline-1, baseline-2 | DB worker 경로 같은 부하(relay 끔) | 7.92, 7.53 | 4.48, 4.28 | 12,000/12,000 전달, 전달 지연 p99 5.24초와 1.06초 |
| saturate(thread 12), saturate(thread 3) | 알림 3,000건 5초 주입, consumer JVM 3대 × thread 4와 × thread 1 | 7.93, 7.80 | 6.25, 5.47 | 두 run 모두 3,000/3,000 전달, 지연 p99 15.9초와 39.9초 |

### 사전 등록 칸별 판정

| 칸 | 재측정 결과 | 판정 |
|---|---|---|
| H1 | n=3 누적(오염 run 1 + clean 2): 세 run 모두 메일 증가 0건, `duplicate` +2,000건 | ✓ 결정(가정), 사전 등록 n=3 충족 |
| H3 | n=3 누적: clean kill9-3은 재배정 12.3초, 누락 0건, 중복 메일 2건(12건 이하) | ✓ 결정(가정), 사전 등록 n=3 충족 |
| H6 | n=2 누적: broker-2 중복 0건, 누락 0건, 복귀 뒤 lag 0까지 52.6초 | ✓ 결정(가정), 사전 등록 n=2 충족 |
| H7 | n=2 누적: DLQ 정확히 5건, 정상 3,000건 처리, 되돌린 3건 계정마다 메일 1통 | ✓ 결정(가정), 사전 등록 n=2 충족 |
| H2 | clean rebalance 1 run: 중복 메일 0건, `failed` 0건, 누락 0건. 규칙은 0건 | ✓ 결정(가정), n=1이라 재검토 조건은 n=3 재실행에서 중복 1건 이상 |
| burst | 부하 종료 뒤 lag 0까지 289.4초(규칙 120초 이하), 중복 0건, 누락 0건 | ✗ 유지(시간 기준), 이전 run의 27건 중복은 clean run에서 재현 0건 |
| H4 | peak-1 p99 61.6초, peak-2 p99 60.4초(규칙 10초 이하), 누락 0건 | ✗ 유지, clean 창에서 오히려 악화 |
| H9 | 처리량: Kafka peak-1 약 99건/s(12,000건 ÷ 부하 60초 + 잔여 61초) 대 DB worker baseline-1 약 195건/s. probe p99: Kafka 617 ms, 312 ms 대 DB worker 111 ms, 71 ms. 앱 JVM `process_cpu_usage` 평균: Kafka 0.028, 0.019 대 DB worker 0.048, 0.030 | 처리량 ✗, probe ✗, CPU ✓. H9 ✗ 유지 |
| H5 | thread 1(3 thread) 처리량 약 68건/s(3,000건 ÷ 주입 5.3초 + 잔여 38.9초)로 Tc 44 ms(가정 30 ms +47%, ±50% 이내), thread 4(12 thread) 실측 약 140건/s 대 예측 272건/s의 51% | Tc ✓ 결정(가정) 유지, 산식 ✗ 유지 |

### rebalance 중복과 burst 중복의 원인 분리

- rebalance clean run은 중복 메일 0건, `failed` 0건이라 이전 run의 7건은 rebalance 고유 결함이 아님
- 대조군 peak-2(rebalance 없음)는 중복 메일 5건과 알림 consumer `failed` 5건이 일치하고 VM load1 8.72로 시작한 run
- burst-1(clean)은 SMTP 읽기 timeout 0건, 중복 0건, 이전 burst의 중복 27건 대 `failed` 27건 일치와 모순 0건
- 따라서 중복 메일은 부하와 CPU 포화로 SMTP 읽기 timeout 3초를 넘긴 뒤 재시도하는 창에서 생기며, rebalance와 상관 확인 0건
- 이전 rebalance run의 `failed` 건수는 수집 0건이라 그 7건의 원인은 확정 불가, 재현은 0건

### 인스턴스 수 산식(실측 Tc 대 예측)

- 산식 `N ≥ T/(1/Tc × e)`에 Tc 44 ms, T = 알림 200건/s를 넣으면 효율 1에서 9 thread, 실측 효율 e = 140 ÷ (4 × 68) = 0.51에서 18 thread
- 18 thread는 partition 12 상한 초과라 이 호스트의 Kafka 경로로 알림 200건/s를 10초 안에 처리하는 구성은 도출 불가
- 12 thread에서도 호스트 CPU가 먼저 포화(이전 run의 컨테이너 CPU 관측)해 효율 0.51은 partition 배정 한계가 아닌 CPU 한계 추정

### 재측정 GUI 증거

- Grafana peak-2 구간 consumer group lag
  - ![grafana-rerun-peak-consumer-group-lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/EXP-191-rerun-grafana-peak-consumer-group-lag.png)
  - sha256 `a45160aac9dd6dfd6394aa35e0b44e58cfdb342bc3873e26df83b7cad1e15093`, 알림 lag 최대 약 1,470건에서 14:41:30 직후 0, 감사 lag 최대 약 1,910건
- Grafana peak-2 구간 처리량
  - ![grafana-rerun-peak-consumer-outcomes-rate](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/EXP-191-rerun-grafana-peak-consumer-outcomes-rate.png)
  - sha256 `16016b492b44aa52cae6fe3e9c10b16dafea2d101d8f39ccfd08429eaefcad04`, 감사 `recorded` 약 260건/s, 알림 `sent` 최대 약 150건/s, `failed`는 하단 선

## 재실행 결과(이슈 #1255, C-1·C-2 교정 환경)

교정된 하네스(자원 한도, 시작 게이트, 부하 워밍업, 도착률 ρ 규칙)로 C-1과 C-2 창을 실행한 결과. 위 "재측정 결과" 절의 값은 지우지 않고 이 절에서 이전 값과 비교

- 구성: 앱 이미지 `atlas-application:ev-f755af03d970`(이전 재측정과 같은 이미지), 통합 브랜치 `b8e6fcf9`와 `f755af03`의 `atlas-*/src` 변경 파일 0개(`git diff --name-only`)라 새 이미지를 빌드하지 않음, README는 HEAD 이미지 빌드를 안내하므로 규칙 밖 판단
- 창: C-1 잠금 `c1` 05:45~06:27(42분), C-2 잠금 `c1` 06:27~07:01(34분), consumer concurrency 4, 앱 JVM 힙 512 MiB, 컨테이너 한도는 README 표 그대로
- 게이트: 사용 run 13건 모두 `CLEAN`, 시작 호스트 load1 4.23~6.49, 스택 유휴 CPU 7.7~23.7%(기준 25% 미만), 게이트 폐기(DIRTY) 0건
- THROTTLED: 13건 전부 표기(`nr_throttled / nr_periods` 0.182~0.261), 상위 3개가 모두 Kafka broker 컨테이너, `kafka-1`이 해당 run `nr_periods`의 82~93%(cpus 0.75 CFS quota), consumer JVM은 상위 3개에 포함 0건. 아래 모든 지연 값은 broker quota 효과를 포함한 값
- 부하 워밍업: C-1은 8 윈도에서 `UNSTABLE`(p95 0.19~0.36초, 범위 0.567, 기울기 0.141, 우상향 추세 없이 0.2~0.36초 사이 등락, 규칙 밖 판단으로 진행), C-2의 Kafka 경로는 8 윈도 `STABLE`(범위 0.059), DB worker 경로는 4 윈도 `STABLE`(범위 0.018)

### 하네스 수정(창 안에서 발견, 자기 시나리오 경로)

| 결함 | 증상 | 수정 |
|---|---|---|
| `warm-window.sh`의 계정 범위 | seed 50,000개에서 윈도 5의 시작 계정 50,401이 범위 밖이라 `report`가 지연 값을 내지 못해(`None`) 첫 워밍업이 중단 | 3 윈도마다 시작 계정을 원복(`48001 + ((n-1) % 3) * 600`, 48,001~49,800). 수정 뒤 8 윈도 모두 값 출력 |
| `scenario.sh rebalance`의 consumer-4 기동 | `ATLAS_APP_IMAGE`가 없으면 `compose up`이 이미지를 새로 빌드하려다 `/build/libs/atlas-application.jar not found`로 실패하고 출력이 `/dev/null`로 버려져 consumer-4 합류 0건 | 실행 중 consumer-1의 이미지를 읽어 `--no-build`로 기동. 수정 뒤 `assigned_lines_after_event` 16, JVM 3 → 2 → 3 |
| README C-1 복귀 명령 | `$S compose c1 stop consumer-4`는 `consumer-scale` profile 없이 대상을 찾지 못하고, `up -d consumer-3`는 같은 빌드 실패 | 복귀 명령에 `ATLAS_APP_IMAGE`, `--profile consumer-scale`, `--no-build` 반영 |

- 영향 run: C-1의 첫 두 rebalance(`rebalance-061119`는 consumer-3 정지만 수행, `rebalance-061438`은 앞 run이 consumer-3를 복구하지 못해 멤버 변화 0건이라 무효)는 아래 rebalance 판정 n에서 제외하고 표에는 기록
- C-2 시작 때 이전 창이 남긴 `consumer-4` 컨테이너(`down`이 profile 밖 서비스를 지우지 못함)를 `docker rm -f`로 제거

### 실행 목록(재실행)

| run | 내용 | 호스트 load1 시작 | 결과 |
|---|---|---:|---|
| saturate-1, saturate-2 | 알림 3,000건 5초 주입, 3대 x thread 4 | 4.23, 6.15 | 3,000/3,000 전달, drain 9.9초와 9.7초, μ = 3,000 ÷ (5 + drain) = 201건/s와 204건/s |
| peak-1, peak-2, peak-3 | 알림 100건/s + 감사 100건/s 60초(λ = 0.5μ) | 5.30, 6.48, 6.37 | 알림 6,000/6,000, 누락 0건, 중복 0건, `failed` 0건, 전달 지연 p99 1.01초, 1.24초, 1.20초, 부하 종료 뒤 lag 0까지 0.1초, 0.2초, 1.3초 |
| rebalance-A(C-1) | peak 도착률 중 consumer-3 정지 15초 뒤 consumer-4 기동 | 4.94 | 6,000/6,000, 중복 0건, `failed` 0건, 누락 0건, 전달 지연 p99 3.66초 |
| rebalance-B(C-1) | 같은 시험 | 6.49 | 6,000/6,000, 중복 0건, `failed` 0건, 누락 0건, 전달 지연 p99 7.46초 |
| rebalance-C(C-2) | 같은 시험 | 5.64 | 6,000/6,000, 중복 0건, `failed` 0건, 누락 0건, 전달 지연 p99 13.40초 |
| rebalance-leave(C-1, n 제외) | consumer-3 정지만(consumer-4 합류 실패) | 5.62 | 6,000/6,000, 중복 0건, `failed` 0건, 전달 지연 p99 3.71초 |
| burst | 알림 600건/s + 감사 900건/s 60초(앞뒤 peak 30초), 계정 1, 6001, 42001 시작 | 5.28 | `ev_account` 50,000건, 알림 요청 48,000건, 메일 48,000/48,000, 중복 0건, 누락 0건, `failed` 0건, 부하 종료 뒤 lag 0까지 184.4초, 전달 지연 p99 185.6초 |
| baseline-1, baseline-2(DB worker) | peak와 같은 알림 100건/s + 감사 100건/s 60초 | 5.78, 4.88 | 6,000/6,000, 전달 지연 p99 0.136초와 0.130초, probe p99 27.6 ms와 18.5 ms, 앱 JVM CPU 평균 0.180과 0.148 |

- ρ 확인: `lag.csv` 표본 간격이 10~15초라 부하 구간 마지막 30초에 2~3개뿐이어서 기울기 규칙은 판정에 부적합(peak-1은 표본 2개 중 마지막이 77건). 규칙 밖 판단으로 부하 종료 뒤 lag 0까지 걸린 시간(0.1~1.3초)과 최대 lag(77, 124, 108건, 도착률 100건/s의 약 1초 분량 안팎)로 ρ < 1을 확인했고 λ × 0.7 재실행은 발생 0건
- peak의 probe(앱 JVM `GET /api/products` 20건/s) p99 38.1 ms, 30.9 ms, 26.4 ms, 앱 JVM `process_cpu_usage` 평균 0.137, 0.094, 0.067

### 칸별 판정(재실행)

| 칸 | 재실행 값 | 이전 값 | 판정 |
|---|---|---|---|
| H4 | 도착률 μ의 0.5배(알림 100건/s)에서 peak 3 run 전달 지연 p99 1.01, 1.24, 1.20초(규칙 10초 이하), 누락 0건 3 run 모두 | 알림 200건/s에서 p99 61.6초, 60.4초 | ✓ 결정(가정), 범위는 "측정한 μ의 0.5배"에 한정. 알림 200건/s는 이번 μ(약 202건/s)와 같아 ρ ≈ 1이고 그 도착률의 실행은 0건 |
| H2 | rebalance 3 run(leave + join) 중복 0건, `failed` 0건, 누락 0건 | n=1에서 중복 0건 | ✓ 결정(가정) n=3, 0건/3의 사건률 95% 상한 63.2%와 양립 |
| burst | lag 0까지 184.4초(규칙 120초 이하), 중복 0건, 누락 0건, `failed` 0건 | 289.4초, 중복 0건 | ✗ 유지(시간 기준 초과). 이전 대비 105.0초 단축 |
| H9 | 처리량: 두 경로 모두 도착률 100건/s를 따라가 비교 불가(알림 6,000건이 부하 60초 + 잔여 0.1~1.3초 안에 전달). probe p99 평균 Kafka 31.8 ms 대 DB worker 23.0 ms. 앱 JVM CPU 평균 Kafka 0.099 대 DB worker 0.164 | 처리량 99건/s 대 195건/s, probe p99 Kafka 617, 312 ms 대 DB worker 111, 71 ms, CPU 0.028, 0.019 대 0.048, 0.030 | ✗ 유지(probe p99가 Kafka 경로 > DB worker 경로). Kafka 경로 3 run 26.4~38.1 ms와 DB worker 2 run 18.5~27.6 ms 범위가 26.4~27.6 ms에서 겹침. 앱 JVM CPU는 규칙 방향(Kafka ≤ DB worker) 충족 |
| H5 | μ 201건/s, 204건/s(thread 12). 이전 thread 3 값 68건/s(인용, 재측정 0건)의 4배 예측 272건/s 대비 74~75% | 실측 약 140건/s, 예측의 51% | ✗ 유지(±20% 밖). 이전 51%에서 74~75%로 상승. thread 3 한 점 대 thread 12 한 점의 비교라 산식 전체 검증은 아님. Tc는 thread 1 재측정 0건이라 판정 0건 |

- 이전 값과의 차이: peak 전달 지연 p99 61.6초 → 1.0~1.2초, burst lag 0 289.4초 → 184.4초, μ 약 140건/s → 약 202건/s, 이유는 도착률 변경(200건/s → 100건/s, ρ ≥ 1 → ρ < 1)과 환경 교정(한도, cpuset)이 함께 바뀐 결과이고 둘의 기여를 나누는 run은 실행 0건, 같은 도착률 200건/s에서 교정 환경 재실행이 없어 "환경 교정 효과"로 단정 0건
- 추정: μ 상승(140 → 202건/s)은 broker와 PostgreSQL 한도 교정과 VM 메모리 경쟁 해소의 영향일 수 있으나 요인 분리 run 0건. 남은 병목 후보는 `kafka-1`의 CPU quota(전 run `nr_periods`의 82~93% throttle)
- rebalance 전달 지연 p99(3.66, 7.46, 13.40초)는 peak p99(1.0~1.2초)보다 길고 run 간 차이가 큼. rebalance 동안 consumer 멤버 변화가 지연을 만든 것으로 추정하나 판정 입력 아님(규칙은 중복과 누락)
- 판정이 바뀌는 칸: H4 ✗ → ✓ 결정(가정)(범위 한정), H2 n=1 → n=3. 기본 경로 승격 결정은 burst ✗, H9 ✗, 산식 ✗(75%, 기준 80% 미만)가 남아 ✗ 유지, ADR-0169와 D-223의 사유와 재검토 조건 수치를 갱신

### 재실행 GUI 증거

- Grafana peak 3 run 구간 consumer group lag(알림 최대 70건, 감사 최대 47건, 매 run 0으로 복귀)
  - ![c1-peak-lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c1-peak-lag.png)
  - sha256 `d643d39670988a9a5bd6289d6a998f099d92a4ddd0b43849ab3906f597a40299`
- Grafana peak 3 run 구간 처리량(감사 `recorded`와 알림 `sent`가 도착률 약 100건/s를 따라감)
  - ![c1-peak-outcomes](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c1-peak-outcomes.png)
  - sha256 `1e007cc60649331b4a08e01368fb56ac30cf4bc7e326057e77dc7d0d9b81b6c2`
- Grafana peak 3 run 구간 record 처리 시간 평균(알림 약 13~24 ms, 감사 약 2~3 ms)
  - ![c1-peak-process-time](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c1-peak-process-time.png)
  - sha256 `aec20a4a1c3675d353c6e1dd0c3ab2037d9f9f1b64d536f6386b44fa959d39ea`
- Grafana 마지막 C-1 rebalance 구간 consumer JVM 수(3 → 2 → 3), DLQ 누적 0
  - ![c1-rebalance-jvm](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c1-rebalance-jvm.png)
  - sha256 `1f0d736511afb674a633af903edb8ed533f8f317a839bf4bc50c49a29da79999`
- Grafana burst 구간 consumer group lag(최대 약 3.4만 건, 06:39:10 직전 0)
  - ![c2-burst-lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c2-burst-lag.png)
  - sha256 `347250d565daf3244e9af2e46efd17fad3a296478e7788fa3e9540c7e8388c2f`
- Grafana burst 구간 처리량(감사 `recorded` 최대 약 430건/s, 알림 `sent` 약 120~230건/s)
  - ![c2-burst-outcomes](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c2-burst-outcomes.png)
  - sha256 `6ae208048c0c6af49ba106afd6f6fdd26fb9b436ed2c677ff93160547fe78f90`
- Grafana burst 구간 consumer JVM 수(3 유지), DLQ 누적 0
  - ![c2-burst-jvm](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c2-burst-jvm.png)
  - sha256 `287231289d7d6f320ab55ae00e01121f5e01f878879998314c71aa3f913f2be2`
- Kafka UI 알림 consumer group(rebalance 직후 STABLE, 멤버 12, partition 12, 총 lag 0)
  - ![c2-kafkaui-group](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c2-kafkaui-group.png)
  - sha256 `edfe44abea329cbdf9a990a66e47f45694b6c3dacc41662744e03e8ba5b21dc5`
- Grafana baseline(DB worker) 2 run 구간 DB outbox 대기 행(최대 1행, `failed` 0)
  - ![c2-baseline-outbox](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c2-baseline-outbox.png)
  - sha256 `b2ecafe90f96877af49b77aae29c2ce51b15e512bdf1b1dc15aca0113497b764`

### 재실행 한계

- ρ < 1 확인은 표본 간격 때문에 규칙의 기울기 대신 lag 0 복귀 시간으로 대체
- 모든 run이 THROTTLED(`kafka-1` quota), 지연 값은 quota 효과를 포함하며 quota를 푼 대조 run은 실행 0건
- 알림 200건/s(ρ ≈ 1)와 saturate thread 1 재측정은 실행 0건, 재검토 조건은 `kafka-1` cpus 상향 뒤 같은 도착률 재실행
- rebalance 3 run은 시작 시점과 멤버 구성이 같지만 run 간 p99 차이가 큼(3.66~13.40초), 사건률 판정은 n=3에서 상한 63.2%와 양립
- 앱 이미지는 `f755af03d970` 재사용, 소스 차이 0개

## 재실행 2차(broker quota 제거)

1차 재실행의 THROTTLED(전 run에서 `kafka-1`이 `nr_periods`의 82~93%)가 교정에서 건 broker CFS quota(cpus 0.75)였음이 확인돼, 통합 브랜치가 `compose.kafka.yaml`에서 quota를 빼고 cpuset 0-7만 남김(`231365ca`). 같은 앱 이미지(`f755af03d970`)와 하네스로 판정 셀(saturate, peak, burst)만 한 창에서 다시 실행. 사전 등록 판정 규칙은 그대로이고, rebalance는 건수와 불변식 칸이라 재실행 0건

- 창: 잠금 `c1` 08:37~09:12 실사용, broker는 `docker inspect`로 `NanoCpus 0`, `CpusetCpus 0-7`, `CpuQuota 0` 확인
- THROTTLED: 사용 run 7건 모두 `THROTTLE_OK`(`nr_throttled / nr_periods` 0.003~0.019, 기준 0.05 이하), 1차는 0.182~0.261, 상위는 application, consumer, postgres로 바뀜(각 1~179 period)
- C 오버레이(`compose.c.yaml`)는 THROTTLED 상위가 broker뿐이었고 broker quota는 공통 파일에서 제거되어 cpus 값 변경 0건, 주석만 갱신
- 하네스 수정: `harness.py watch`가 group마다 스레드로 describe(1차는 직렬 호출로 표본 간격 10~15초). 이번 표본 간격 중앙값 1.6~1.8초(`peak` 3 run, 알림 group 표본 56~57개)
- 게이트: 사용 run 모두 `CLEAN`(guard 종료코드 0, 유휴 CPU 5.8~16.3%). 호스트 load1은 기록만이고 시작 값이 8 이상인 run은 아래 표에 별도 표기

### 실행 목록(2차)

| run | 내용 | 호스트 load1 시작 | 결과 |
|---|---|---:|---|
| saturate | 알림 3,000건 5초 주입, 3대 x thread 4 | 12.02(8 이상) | 3,000/3,000 전달, drain 5.9초, μ = 3,000 ÷ (5 + 5.9) = 275건/s |
| peak-1, peak-2, peak-3 | 알림 130건/s + 감사 100건/s 60초 | 8.08(8 이상), 9.07(8 이상), 9.26(8 이상) | 알림 7,800/7,800, 누락 0건, 중복 0건, `failed` 0건, 전달 지연 p99 0.27초, 0.26초, 0.31초, 부하 종료 뒤 lag 0까지 0.2초(3 run 모두) |
| burst | 알림 600건/s + 감사 900건/s 60초(앞뒤 peak 30초) | 7.30 | `ev_account` 50,000건, 알림 요청 48,000건, 메일 48,000/48,000, 중복 0건, 누락 0건, `failed` 0건, 부하 종료 뒤 lag 0까지 42.2초, 전달 지연 p99 58.1초 |

- 도착률: μ의 0.5배는 137건/s이나 `ev_load`가 100 ms마다 알림 도착률 ÷ 10의 정수 건을 넣어 137은 130건/s로 내림되고 기대 건수(8,220건)와 어긋남(규칙 밖 판단: 130건/s = 0.47μ로 고정, 기대 7,800건). 처음 돌린 137 설정 2 run은 기대 건수 어긋남으로 drain 대기 300초를 채우고 중단되어 판정에서 제외(전달 7,800건, 지연 p99 0.40초와 0.28초, 누락 0건, 같은 방향)
- ρ 확인(부하 구간 마지막 30초 알림 lag 기울기, 표본 16개): +0.04건/s, -0.23건/s, -0.08건/s(peak-1의 +0.04건/s는 30초 동안 1.2건이고 최대 lag 26건의 5% 이내, 부하 종료 뒤 0.2초 안에 lag 0이라 증가 0으로 판정, 규칙 밖 판단), λ × 0.7 재실행 발생 0건
- peak 보조 값: probe(앱 JVM `GET /api/products` 20건/s) p99 41.8 ms, 50.3 ms, 53.7 ms, 앱 JVM `process_cpu_usage` 평균 0.095, 0.125, 0.094. baseline 재측정 0건이라 H9 재판정 입력 아님

### 칸별 판정(2차)

| 칸 | 2차 값 | 1차 값 | 이전 재측정 값 | 판정 |
|---|---|---|---|---|
| H4 | 알림 130건/s(0.47μ)에서 p99 0.27, 0.26, 0.31초(규칙 10초 이하), 누락 0건 3 run 모두 | 알림 100건/s에서 p99 1.01, 1.24, 1.20초 | 알림 200건/s에서 p99 61.6, 60.4초 | ✓ 결정(가정), 범위는 "측정한 μ의 약 0.5배(알림 130건/s)"에 한정. 알림 200건/s는 μ(275건/s)의 0.73배이고 그 도착률의 실행은 0건 |
| burst | lag 0까지 42.2초(규칙 120초 이하), 중복 0건, 누락 0건, `failed` 0건 | 184.4초 | 289.4초 | ✓ 결정(가정)(✗ → ✓). 사전 등록 규칙(120초 이하)을 충족 |
| H5 | μ 275건/s, 예측 272건/s(이전 thread 3 값 68건/s × 4)의 101% | μ 201, 204건/s, 예측의 74~75% | 약 140건/s, 51% | ✓ 결정(가정)(±20% 이내). 입력인 68건/s가 이전 환경의 thread 3 값이고 재측정 0건이라 한 점 비교에 한정 |
| H2 | 재실행 0건 | rebalance 3 run 중복 0건 | n=1 | 1차 판정 유지(✓ 결정(가정), n=3, 사건률 95% 상한 63.2%와 양립) |
| H9 | baseline 재실행 0건, peak 보조 값만 수집 | ✗(probe p99 Kafka 31.8 ms 대 DB worker 23.0 ms) | ✗ | ✗ 유지(1차 값). 2차 peak는 도착률이 130건/s로 달라 1차 baseline(100건/s)과 직접 비교 불가 |

- 1차 대비 차이: μ 201~204 → 275건/s(+35~37%), burst lag 0 184.4초 → 42.2초(-77%), peak p99 1.0~1.2초 → 0.26~0.31초, 같은 앱 이미지, 같은 시드, 같은 하네스에서 broker quota 제거와 호스트 시점이 함께 바뀜, 호스트 load1 시작 값이 1차(4.2~6.5)보다 2차(7.3~12.0)가 높은데도 값이 좋아졌으므로 quota 제거가 주 요인이라는 추정과 양립하나 요인을 분리하는 run은 실행 0건
- 추정: `kafka-1`이 처리량 병목이었고(1차 82~93% throttle) 제거로 produce, fetch 지연이 줄었을 가능성. 이전 재측정의 burst 289.4초와 peak 지연 p99 60초대는 CPU quota와 도착률 ρ ≥ 1이 겹친 값
- ρ 값: peak는 ρ = 130 ÷ 275 = 0.47, 알림 200건/s이면 ρ = 0.73으로 처리 가능한 구간이나 실행 0건
- 한계: `ev_load`와 `psql`이 postgres 컨테이너 안에서 돌아 SUT와 CPU 분리 불가, 도착 간격 등간격이라 p99는 하한 쪽 값, 호스트 load1 시작이 8 이상인 run이 saturate, peak 2~3(게이트는 컨테이너 유휴 CPU 기준 통과)

### 재실행 2차 GUI 증거

- Grafana peak 3 run 구간 consumer group lag(알림 최대 21건, 감사 최대 10건, 매 run 0으로 복귀)
  - ![c3-peak-lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c3-peak-lag.png)
  - sha256 `18792048d6c1bb536653ca6ad04a011f49b81430c906593e991d7baea021e5ae`
- Grafana peak 3 run 구간 처리량(알림 `sent` 약 130건/s, 감사 `recorded` 약 100건/s)
  - ![c3-peak-outcomes](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c3-peak-outcomes.png)
  - sha256 `3a6477b62f53ff2ba623646cca377e7314ddf2b650adf9691feb19055ba70597`
- Grafana peak 3 run 구간 record 처리 시간 평균(알림 약 15~21 ms, 감사 약 2~3 ms)
  - ![c3-peak-process-time](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c3-peak-process-time.png)
  - sha256 `b83b28227d6c57aeea36bfc384943eade85a400173ff488a727713547d516f51`
- Grafana burst 구간 consumer group lag(감사 최대 약 6,700건, 알림 최대 약 2,500건, 마지막에 0)
  - ![c3-burst-lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c3-burst-lag.png)
  - sha256 `e15feac9f701e05806dede268bb185becdc43b99281f4743374ddedb086f3b7f`
- Grafana burst 구간 처리량(감사 `recorded` 최대 약 780건/s, 알림 `sent` 약 270~390건/s)
  - ![c3-burst-outcomes](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c3-burst-outcomes.png)
  - sha256 `0c4f36e069224d3de0e52b48aa1c708169d9df504fbd03c40ed382ce29a0107e`
- Grafana burst 구간 consumer JVM 수(3 유지), DLQ 누적 0
  - ![c3-burst-jvm](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c3-burst-jvm.png)
  - sha256 `140b94dc849ff968ccb9634639951ebab592e78d396f3777f303dacaff5668da`
- Kafka UI 알림 consumer group(STABLE, 멤버 12, partition 12, 총 lag 0)
  - ![c3-kafkaui-group](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/c3-kafkaui-group.png)
  - sha256 `638f68399504965ce16fe74ddd9bb765ee58cbac92c7ead73f463ffc909e0213`

## 재실행 3차 사전 등록(이슈 #1257)

[#1257](https://github.com/Neo1228/ATLAS/issues/1257)의 시나리오 C. 이 절은 측정 run 전에 고정하며 앞 절의 판정 규칙(H1~H9, 재측정, 재실행 2차)은 변경 0건

### 공백과 범위

- H9 공백: DB worker baseline은 알림 100건/s + 감사 100건/s(재실행 1차)에서만 측정, 2차 Kafka peak는 알림 130건/s + 감사 100건/s라 도착률이 달라 직접 비교 불가
- H5 공백: 2차 산식 일치(예측 272건/s 대비 실측 275건/s, 101%)는 입력 68건/s가 이전 환경의 thread 3 값이라 한 점 비교
- 이번 창의 셀: 같은 도착률(알림 130건/s + 감사 100건/s)의 DB worker baseline 3 run, DB worker 처리율 saturate 1 run, 같은 창의 Kafka peak 1 run, Kafka 경로 saturate thread 3, 6, 12
- 범위 밖: 기본 경로 승격의 실제 변경(재논의 조건 충족 여부만 기록), 운영 SLO 주장(아래 SLO는 가정), D 시나리오 셀

### 외부 근거

열람해 확인한 문장만 인용하며 사설 자료는 신뢰 판단 근거를 따로 적음. 인용 문장은 한국어로 요약하고 수식과 설정명은 원문 유지

| ID | 출처 | 유형과 신뢰 판단 | 확인한 내용 | 설정과 규칙에 미친 영향 |
|---|---|---|---|---|
| E1 | [Confluent, How to choose the number of topics/partitions](https://www.confluent.io/blog/how-choose-number-topics-partitions-kafka-cluster/) | 공식(벤더 블로그). 저자 Jun Rao, 본문에 Kafka 공동 창시자로 소개. 2015년 글이라 현재 버전과 차이 가능 | consumer 쪽 병렬도는 소비하는 partition 수가 상한. 필요 partition 수는 `max(t/p, t/c)`(t 목표 처리량, p 단일 partition 생산 처리량, c 단일 partition 소비 처리량). consumer 처리량은 애플리케이션 로직 속도에 달려 있어 직접 측정 필요 | partition 12 유지(변경 0건). thread 3, 6, 12가 모두 12 이하라 partition 배정은 한계가 아닌 구간. c를 이 창에서 saturate로 직접 측정 |
| E2 | [Apache Kafka 4.1 consumer configs](https://kafka.apache.org/41/configuration/consumer-configs/) | 공식 | `max.poll.interval.ms` 기본 300000(5분)이며 poll 간격이 넘으면 group이 rebalance. `max.poll.records` 기본 500. `heartbeat.interval.ms`는 `session.timeout.ms`보다 작게, 보통 1/3 이하 | 앱 설정(`max-poll-records` 20, session 10초, heartbeat 3초는 1/3)이 규칙 안이라 변경 0건. record 처리 평균 15~21 ms(2차 패널)이면 20건 poll은 약 0.3~0.4초로 300초의 0.1% 수준(계산) |
| E3 | [AWS Builder Center, Partitions as the unit-of-parallelism](https://builder.aws.com/content/2duRpIpNka43t1kAKEufVqb79X5/apache-kafka-partitions-as-a-unit-of-parallelism) | 사설. 작성자 Anonymous 표기, 2024-03, 신뢰도 낮은 편이며 E1과 같은 구조의 산식 | `NUM_PARTITIONS = MAX(T/W, T/R)`(W 쓰기, R 읽기 처리량). 측정한 읽기 처리량은 비즈니스 로직 처리를 반영하지 않으므로 재량으로 쓰라고 경고 | saturate를 SMTP 전송과 inbox를 포함한 end-to-end로 측정(비즈니스 로직 포함) |
| E4 | [Instaclustr, Kafka Parallel Consumer Part 1](https://www.instaclustr.com/blog/kafka-parallel-consumer-part-1) | 사설. 업체 엔지니어 Paul Brebner, 2023-04, 그래프 제시, 재현 코드 직접 확인 0건 | group당 consumer 수는 partition 수가 상한. Little's Law(Concurrency = Throughput x Time)가 consumer 수(동시성), 처리량, record 처리 시간의 관계를 제시 | 필요 thread N = λ x Tc를 계산 항목으로 배치(λ는 알림 130건/s) |
| E5 | [Zalando, How to set an ideal thread pool size](https://engineering.zalando.com/posts/2019/04/how-to-set-an-ideal-thread-pool-size.html) | 사설. 회사 엔지니어링 블로그, 2019-04 | Brian Goetz 식 `threads = cores x (1 + wait time / service time)`와 Little's law `L = λ x W`로 병렬 worker 수와 목표 처리량의 관계를 계산 | thread를 늘려도 CPU가 먼저 포화하는지 판별하려고 saturate run의 consumer JVM CPU 사용 core 수를 컨테이너 `cpus`(1.0)와 함께 기록 |
| E6 | [Marc Brooker, Telling Stories About Little's Law](https://brooker.co.za/blog/2018/06/20/littles-law) | 사설. AWS 엔지니어 개인 블로그, 2018, 분산 시스템 분야에서 널리 인용 | 평균 동시성 L = 도착률 λ x 체류 시간 W. 직접 관측이 어려운 capacity를 도착률과 지연에서 추정 | Tc 역산(Tc = thread 수 ÷ μ)과 필요 thread 수 계산의 근거 |
| E7 | [Channel 기술 블로그, 카프카 파티션 개수 산정식 설계 여정](https://docs.channel.io/tech-blog/ko/articles/teh-kafka-parition-calculation-17439f55) | 사설. 국내 기업 엔지니어링 블로그, 기준값 측정 방법 서술 | `required_partitions = ceil(max(producer_peak / ingress_per_partition, consumer_requirement / egress_per_partition))`, `consumer_requirement = max(avg x (1 + consumer_down_time / catchup_time), peak)`. E1의 식을 리틀의 법칙과 같은 관점으로 해석 | consumer 정지 15초를 60초 안에 따라잡는 데 필요한 처리율 130 x (1 + 15/60) = 162.5건/s를 계산 항목으로 배치(따라잡기 60초는 이 문서의 가정) |
| E8 | [우아한형제들, 카프카 컨슈머 동적 쓰로틀링 적용 사례](https://techblog.woowahan.com/20156) | 사설. 회사 기술 블로그, 운영 사례 | consumer를 수평 확장해도 의존하는 DB나 API 같은 외부 시스템 부하 확인 필요. 사례에서 마스터 DB CPU가 80% 이상이 되어 알람이 발생했고, consumer 그룹의 최대 처리량은 외부 시스템 자원 한계가 결정 | thread를 늘려도 같은 account DB와 SMTP를 쓰므로 run마다 PostgreSQL 컨테이너 CPU 사용량을 같이 기록 |
| E9 | [Spring for Apache Kafka, Message Listener Containers](https://docs.spring.io/spring-kafka/reference/kafka/receiving-messages/message-listener-container.html) | 공식 | `container.setConcurrency(3)`이 `KafkaMessageListenerContainer` 인스턴스 3개를 생성. concurrency가 1보다 크면 static membership의 `group.instance.id`에 `-n` 접미사 추가 | 앱의 `atlas.notification.consumer.concurrency`가 JVM당 thread 수. 총 thread는 JVM 3대 x concurrency(1, 2, 4) |
| E10 | [Confluent Parallel Consumer README](https://github.com/confluentinc/parallel-consumer) | 공식(Confluent 오픈소스) | partition 수를 늘리지 않고 단일 consumer 안에서 병렬도를 높이는 방식을 소개 | E1, E4의 "partition이 상한"은 기본 Java consumer 기준. 이번 범위(thread 12 이하, partition 12)에서는 미사용, partition 상한에 닿을 때의 후속 대안으로만 기록 |
| E11 | [Debezium, Reliable Microservices Data Exchange With the Outbox Pattern](https://debezium.io/blog/2019/02/19/reliable-microservices-data-exchange-with-the-outbox-pattern/) | 공식(프로젝트 블로그). CDC 제품 쪽 이해관계 존재 | log 기반 CDC는 "polling 기반 방식과 달리" 낮은 오버헤드로 거의 실시간 이벤트를 캡처 | CDC 쪽 이점 주장이며 수치 제시 0건이라 비교 입력 아님. DB worker polling의 대안 후보로만 기록 |
| E12 | [microservices.io, Polling publisher](https://microservices.io/patterns/data/polling-publisher.html), [Transaction log tailing](https://microservices.io/patterns/data/transaction-log-tailing.html) | 사설. 저자 Chris Richardson(저서 Microservices Patterns), 패턴 카탈로그 | polling은 모든 SQL DB에서 동작하고 단점은 이벤트를 순서대로 발행하기 까다로움. log tailing은 DB별 전용 솔루션이 필요하고 중복 발행 회피가 까다로우며 상대적으로 생소 | 두 방식의 단점을 모두 확인. 알림은 계정 단위 메일 1통이라 순서 요구 0건, 감사는 xmin cursor로 순서를 유지(ADR-0067) |
| E13 | [AWS Prescriptive Guidance, Transactional outbox](https://docs.aws.amazon.com/prescriptive-guidance/latest/cloud-design-patterns/transactional-outbox.html) | 공식 | 예제 구현이 `@Scheduled(fixedDelayString = "${sqs.polling_ms}")`로 outbox 행을 batch 크기만큼 읽어 보낸 뒤 삭제. 중복 발행 가능성이 있어 소비 쪽을 멱등하게 만들고 처리한 메시지를 기록하라고 권고 | DB worker의 poll 간격과 batch 크기가 설정값인 구조와 동일. 소비 쪽 inbox 중복 제거(H1)와 방향 일치 |
| E14 | [DEV Community, Outbox Pattern: When CDC Beats Polling, When Polling Beats CDC](https://dev.to/gabrielanhaia/outbox-pattern-when-cdc-beats-polling-when-polling-beats-cdc-4dj4) | 사설. 개인 글, 수치 근거와 재현 코드 제시 0건, 신뢰도 낮은 편 | polling tick이 1초면 p50 약 500 ms. tick을 100 ms로 줄이면 대부분 빈 결과인 index scan이 늘어남. CDC 우위는 약 20k events/s 이상. 소규모 팀에는 polling이 더 안전한 기본값 | E11과 결론이 엇갈림(아래 충돌 항목). 지연 하한 모델 p50 ≈ poll 간격 ÷ 2를 DB worker 해석에 사용: poll 100 ms는 약 50 ms, 출하 기본 1초는 약 500 ms |
| E15 | [우아한형제들, 우리 팀은 카프카를 어떻게 사용하고 있을까](https://techblog.woowahan.com/17386) | 사설. 회사 기술 블로그, 운영 사례 | MySQL source connector를 이용한 Transactional Outbox Pattern으로 데이터와 메시지 전송의 정합성을 확보하고 카프카로 이벤트 순서를 보장 | CDC 채택 사례. 처리 규모 수치 확인 0건이라 이번 도착률(130건/s)과 직접 비교 불가 |
| E16 | [OneEnv, Transactional Outbox Pattern: Outbox Polling vs Debezium CDC](https://blog.oneenv.io/articles/transactional-outbox-pattern-outbox-polling-vs-debezium-cdc) | 사설. 작성자 불명, 신뢰도 낮은 편 | poll 간격은 trade-off: 짧으면 지연은 낮지만 빈 테이블에도 질의 부하, 길면 DB 부하는 낮지만 지연 증가. batch가 가득 오면 빠르게 poll하고 비면 늦추는 방식을 소개 | 출하 기본값(batch 20, poll 1초)과 하네스 값(batch 500, poll 100 ms)의 차이를 별도 셀로 측정하는 이유 |
| E17 | [PostgreSQL 문서, SELECT](https://www.postgresql.org/docs/current/sql-select.html) | 공식 | `SKIP LOCKED`는 queue-like table을 여러 consumer가 읽을 때의 lock contention을 피하는 용도. row-level lock에만 적용되고 table-level `ROW SHARE` lock은 일반 방식 | 앱의 `claimNext`가 `FOR UPDATE SKIP LOCKED`를 쓰며 앱 JVM 2대의 worker가 서로 다른 행을 잡는 전제(ADR-0102) |
| E18 | [Crunchy Data, Message Queuing using Native PostgreSQL](https://www.crunchydata.com/blog/message-queuing-using-native-postgresql) | 사설. PostgreSQL 전문 벤더 블로그, 2021, 쿼리 예제 제시 | `LIMIT 10 FOR UPDATE SKIP LOCKED`는 두 번째 backend를 막지 않고 겹치지 않는 batch를 돌려줌 | batch claim 방식 확인. 현 구현은 행 1건 claim을 반복하므로 한 poll의 batch 500은 claim 반복 횟수 상한 |
| E19 | [codenotes.tech, SKIP LOCKED vs FOR UPDATE vs Advisory Locks](https://codenotes.tech/blog/skip-locked-vs-for-update-vs-advisory-locks) | 사설. 저자 불명이나 재현 repo와 raw 출력 공개, 216 run에 설정당 3회 반복 | PostgreSQL 15~17에서 `SKIP LOCKED`가 16 worker에 약 12,200~12,800 claims/s(단일 worker의 약 3.5배), 한계는 WAL 쓰기. 기본 autovacuum 설정의 150초 run에서 15,231 → 약 3,100 claims/s, 표 튜닝 시 약 15,800 | 이 창 규모(알림 130건/s, worker 2개)는 claim 상한의 약 1%(130 ÷ 12,200)라 claim이 병목 후보가 아님. DB worker 처리율은 SMTP 포함 처리 시간 x worker thread 수가 정할 것으로 예측(H9c) |
| E20 | [cstsolution, How many jobs a second can a Postgres queue really handle?](https://cstsolution.com/blog/how-fast-is-a-postgres-queue) | 사설. 저자 불명, 노트북 단일 환경, 수치 제시 | 16 worker에서 peak 16,038 claims/s, 100 worker는 6,573~7,069/s. 8 worker에서 row lock 대기 0.1%, WAL 58%. 튜닝 없는 설정에서 1분 안에 16,141 → 5,770/s로 하락 | E19와 같은 방향(WAL과 vacuum이 한계). 절대값은 하드웨어가 달라 직접 비교 불가 |
| E21 | [Microsoft Community Hub, Potential Consequences of Using Postgres as a Job Queue](https://techcommunity.microsoft.com/blog/adforpostgresql/potential-consequences-of-using-postgres-as-a-job-queue/4514332) | 공식(벤더 블로그) | 수천 동시 worker에서 MultiXact SLRU 경합, heap bloat, vacuum 압박 누적. 규모가 크지 않으면 Postgres의 job queue 사용은 타당 | 병목 진단이 E19, E20(WAL, vacuum)과 다름(아래 충돌 항목). 이 창 규모 밖 |
| E22 | [PlanetScale, Keeping a Postgres queue healthy](https://planetscale.com/blog/keeping-a-postgres-queue-healthy) | 공식(벤더 블로그). 저자 Simeon Griggs, 2026-04 | 잘 튜닝한 cluster는 초당 수만 job을 처리. 문제는 dead tuple 정리이고 vacuum은 활성 transaction이 참조 가능한 dead tuple은 삭제 불가 | outbox가 DELETE 방식이라 dead tuple이 생기는 점 확인. ADR-0128 보류(autovacuum, partition, retention DDL 0건) 유지 |
| E23 | [DBOS, Making Postgres Queues Scale](https://www.dbos.dev/blog/making-postgres-queues-scale) | 사설. 벤더 블로그, 초당 30K workflow 사례 | worker 간 경합은 locking clause(`SKIP LOCKED`)로 풀림. 초당 약 1000건을 넘는 dequeue에서는 REPEATABLE READ 때문에 serialization failure가 다수 발생 | 병목 진단이 또 다름(isolation level). 이 창 규모 밖 |

- 열람 결과: 위 23건을 열어 문장을 확인. 열람 0건 또는 인용 불가 3건: Uber Kafka Consumer Proxy 글(직접 접근 HTTP 406, 읽기 프록시 본문에서 인용 문장 확인 0건), Brandur의 transactional staged job drain 글(본문은 열었으나 이 질문에 쓸 문장 확인 0건), 2ndQuadrant의 `SKIP LOCKED` 글(EDB 이전 페이지, 본문 없음)
- 충돌 1: E11(log 기반 CDC가 낮은 오버헤드, 거의 실시간)과 E14(소규모 팀에는 polling이 더 안전한 기본값, CDC 우위는 약 20k events/s 이상)가 기본 선택지에서 엇갈림. 둘 다 수치 근거 0건이라 이 문서는 어느 쪽도 채택하지 않고 이번 측정(전달 지연, CPU)으로 판단
- 충돌 2: E12는 polling과 log tailing 모두 단점을 적어 한쪽 우위 결론 0건
- 충돌 3: E19, E20은 한계를 WAL 쓰기와 vacuum으로, E21은 MultiXact SLRU 경합으로, E23은 isolation level의 serialization failure로 진단해 병목 원인이 엇갈림. 공통점은 모두 worker 수십 개 이상, 초당 수천 건 이상이라 이 창(알림 130건/s, worker 2개) 밖
- 충돌 4: E1, E4는 병렬도의 상한을 partition 수로 보고 E10은 라이브러리로 상한을 넘는 방식을 소개. 이번 범위(thread 12 이하, partition 12)는 두 설명이 같은 결과를 내는 구간
- 충돌 5: E19(약 12,200~12,800 claims/s)와 E20(16,038 claims/s)의 절대값 차이는 하드웨어와 PostgreSQL 설정 차이로 추정(원인 확정 불가), 이 창은 두 값 모두의 1% 안팎

### 외부 근거에 따른 설정과 규칙

| 항목 | 값 | 연결한 근거 |
|---|---|---|
| partition 수와 thread 수 | partition 12 유지, Kafka 경로 thread 3, 6, 12(JVM 3대 x concurrency 1, 2, 4) | E1(상한은 partition 수), E9(concurrency는 thread 수) |
| thread 수별 saturate | 알림 3,000건 5초 주입의 end-to-end 처리율 μ(thread 수) | E1(c는 직접 측정), E3(비즈니스 로직 포함 측정) |
| 필요 thread 수 계산 | N ≥ λ x Tc, λ = 130건/s, Tc = 3 ÷ μ(3) | E4, E5, E6 |
| 따라잡기 여유 계산 | 130 x (1 + 15/60) = 162.5건/s 이상의 처리율 | E7 |
| CPU 비교 기준 | 앱 JVM 평균(기존 규칙)에 더해 앱 JVM과 consumer JVM의 CPU 합(cgroup `usage_usec`) | E8(consumer로 부하가 옮겨 가도 같은 DB와 SMTP를 씀). 소비 작업이 옮겨 간 consumer JVM이 기존 규칙에서 빠지는 결함을 보정 |
| DB worker 설정 | batch 500, poll 100 ms(직전 baseline과 같음) + 출하 기본값(batch 20, poll 1초) 선택 셀 | E13, E14, E16(poll 간격이 지연과 질의 부하의 trade-off) |
| DB worker 처리율 가설 | claim이 병목이 아니므로 μ_db ≈ worker thread 수 ÷ Tc_db. worker thread는 `accountNotificationTaskScheduler`의 pool 크기 1 x 앱 JVM 2대 = 2 | E17~E20(claim 상한은 알림 130건/s의 약 100배) |
| 변경 0건 | consumer 설정(max-poll-records 20, session 10초, heartbeat 3초), partition 12, outbox DELETE 방식 | E2, E22 |

### 사전 등록 판정

가정 수치는 모두 `✓ 결정(가정)`이며 실측으로 대체

- SLO 가정: 알림 메일 전달 지연 p99 10초 이하, 누락 0건(H4와 같은 값). 인증 메일 체감 대기 상한을 가정한 값으로 외부 근거 0건, 재검토 조건은 실제 SLO 정의
- 도착률: 알림 130건/s + 감사 100건/s 60초(알림 7,800건 기대). `ev_load`가 100 ms마다 도착률 ÷ 10의 정수 건을 넣어 137건/s(0.5μ)를 130건/s로 내림한 2차와 같은 값
- 경로: DB worker는 relay와 consumer 없이 앱 JVM 2대의 worker(batch 500, poll 100 ms), Kafka는 앱 JVM 2대의 relay와 consumer JVM 3대(thread 12). DB worker 경로에는 감사 consumer가 없어 감사 100건/s는 `domain_audit_event` INSERT만 있고 소비 0건

| 칸 | 가설 | 측정 | 판정 규칙(측정 전 고정) |
|---|---|---|---|
| H9′-a 지연 | DB worker가 같은 도착률에서 SLO 가정을 충족하는가 | baseline 3 run의 전달 지연 p99와 누락 | 3 run 모두 p99 10초 이하이고 누락 0건이면 DB worker 충족. 한 run이라도 초과 또는 누락이면 DB worker 위반 |
| H9′-b 지연 비교 | Kafka 경로가 지연 기준으로 DB worker보다 나은가 | 같은 창 Kafka peak 1 run(thread 12)과 2차 peak 3 run(p99 0.26, 0.26, 0.31초, 인용) | DB worker 위반이고 Kafka 충족이면 "지연 근거 있음". 둘 다 충족이면 "지연 동등(승격 근거 0건)". 둘 다 위반 또는 Kafka만 위반이면 "지연 근거 0건" |
| H9′-c CPU | Kafka 경로의 JVM CPU가 DB worker 이하인가 | 알림 1,000건당 JVM CPU core-초(앱 JVM 2대 + consumer JVM 3대의 cgroup `usage_usec` 증가분 ÷ 알림 건수 x 1,000, 부하 시작부터 drain 끝까지) | Kafka ≤ DB worker이면 ✓, 초과이면 ✗. 차이가 DB worker 3 run 범위(최대 − 최소) 이하이면 "차이 0건". 기존 규칙(앱 JVM `process_cpu_usage` 평균 Kafka ≤ DB worker)도 같이 계산하고 두 결과가 갈리면 둘 다 기록하되 JVM 합을 우선(규칙 밖 판단 표기) |
| H9′-d probe | 앱 JVM 응답 지연이 DB worker 이하인가 | `GET /api/products` 20건/s p99, baseline 3 run 대 Kafka peak | Kafka ≤ DB worker 3 run 최댓값이면 ✓, 초과이면 ✗(기존 H9 규칙 유지) |
| H9c DB worker 처리율 | DB worker 처리율 μ_db ≈ 2 ÷ Tc_db이고 130건/s에서 ρ_db = 130 ÷ μ_db | `dbsaturate`: 알림 3,000건 5초 주입 후 outbox가 빌 때까지 시간, μ_db = 3,000 ÷ (5 + drain) | 예측 일관성: (130 − μ_db) x 60 ÷ μ_db > 10이면 H9′-a에서 위반 예측, 이 예측과 baseline p99의 10초 기준 방향이 같으면 일관, 다르면 규칙 밖 판단으로 원인 기록 |
| H5′ 선형성 | μ(thread)가 thread 수에 비례 | Kafka saturate thread 3, 6, 12 각 1 run(알림 3,000건 5초 주입, μ = 3,000 ÷ (5 + drain)) | μ(6)이 2 x μ(3)의 ±20% 이내이고 μ(12)가 4 x μ(3)의 ±20% 이내이면 ✓ 결정(가정)(선형, 측정 범위 thread 3~12). 한 점이라도 밖이면 ✗(그 점을 기록). 밖일 때 원인 분리: consumer JVM CPU 사용 core 수 ÷ `cpus` 1.0이 0.9 이상이면 CPU 한계, 미만이면 CPU 한계 아님(원인 확정 불가) |
| Tc 가정 | Tc(3 thread) = 3 ÷ μ(3)이 가정 30 ms와 ±50%(15~45 ms) 이내 | 위 μ(3) | 이내이면 가정 유지, 밖이면 가정 행을 실측으로 교체. 2차 μ(12) 275건/s와 μ(3) x 4의 비는 다른 창 값이라 참고만 |
| 승격 재논의 조건 | 재논의 조건(ADR-0169 재검토 표 2행)의 충족 | 위 칸 전부 | baseline 3 run이 유효(게이트 CLEAN, 알림 7,800건 요청)이면 "선행 측정 완료". 그 위에서 H9′-b가 "지연 근거 있음", 또는 H9′-b가 "지연 동등"이면서 H9′-c와 H9′-d가 모두 ✓이면 "재논의 조건 충족". 그 외는 "재논의 조건 불충족"이며 ✗ 유지 사유를 측정값으로 갱신. 승격 실행은 범위 밖 |

- 규칙에 없는 분기는 결과 절에 "규칙 밖 판단"으로 기록
- 판정이 바뀌면 ADR-0169와 `decision-log` D-223 행을 같은 PR에서 수정. 판정이 바뀌지 않아도 baseline 재측정 완료로 "남은 선행 측정" 문구는 결과 수치로 교체
- 통계: baseline n=3에서 위반 0건이면 위반률의 95% 상한 63.2%와 양립. Kafka 쪽은 같은 창 n=1과 다른 창 인용 3 run이라 창 효과를 분리하는 run은 0건

### 실행 계획과 무효 규칙

| 순서 | 셀 | run 수 | 우선순위 | 근거 |
|---|---|---:|---|---|
| 1 | 스택 기동(DB worker 경로), seed 50,000, 부하 워밍업 | 1 | P0 | 기동 직후 JIT와 cache 미가열 방지 |
| 2 | DB worker baseline(batch 500, poll 100 ms) | 3 | P0 | H9′-a, H9′-c, H9′-d |
| 3 | DB worker saturate | 1 | P0 | H9c |
| 4 | DB worker 출하 기본값 saturate(batch 20, poll 1초, 재기동 뒤 워밍업 0건) | 1 | P2 | 출하 기본값의 처리율 확인. 시간 부족 시 실행 0건 |
| 5 | Kafka 경로 전환(thread 12), lag 0 대기, 부하 워밍업 | 1 | P0 | 이전 DB worker run이 쌓은 감사 행을 relay가 처음부터 읽으므로 초기화 |
| 6 | Kafka peak(thread 12) | 1 | P0 | H9′-b, H9′-c, H9′-d |
| 7 | Kafka saturate thread 12 | 1 | P1 | H5′ |
| 8 | consumer thread 6 재기동, 부하 워밍업, saturate | 1 | P0 | H5′ |
| 9 | consumer thread 3 재기동, 부하 워밍업, saturate | 1 | P0 | H5′, Tc |

- 창: 잠금 tag `c1`, `acquire c1 50`(목표 사용 40분). 순번은 시나리오 B 다음
- 시간 규칙: 4번 셀은 창 시작 18분이 지났으면 생략, 9번 셀은 창 시작 40분이 지났으면 생략하고 실행 0건으로 기록(그 경우 H5′는 thread 6, 12의 두 점)
- 무효와 폐기: 게이트 DIRTY 또는 DISCARD는 폐기 후 같은 셀 재시도(최대 3회), 알림 요청 건수가 7,800건이 아니면 무효, 첫 윈도가 아닌 워밍업의 `UNSTABLE`은 규칙 밖 판단으로 기록한 뒤 측정 계속
- 하네스 변경(자기 디렉터리): `scenario.sh`에 `dbsaturate` 셀과 컨테이너 cgroup CPU 증가분(`cpu_load_window`)과 DB worker outcome 수집, `warm-window.sh`의 DB worker 경로 대기(`WARM_PATH=db`, 이전에는 inbox 600건을 기다려 윈도마다 120초를 채움), `harness.py`의 `lag0`, Grafana 패널 7(DB worker 처리량)과 8(JVM CPU), 단계 실행 스크립트 `window-1257.sh`
- 증거 계획: 패널 6(`atlas_account_notification_pending`, 이전에 baseline 패널이 No data였던 원인은 패널 1, 2가 consumer JVM 지표만 질의해서), 패널 7, 패널 8, Kafka peak의 패널 1, 2

## 재실행 3차 결과(이슈 #1257)

위 "재실행 3차 사전 등록"의 규칙 그대로 판정. 값은 `results.jsonl`의 건수, 시각, cgroup `cpu.stat`에서 계산(원자료는 저장소 밖)

### 창과 게이트

- 창: 잠금 `c1` 11:26~12:11(45분), 시작 게이트 대기 10분(호스트 load1 17.85 → 5.05, 다른 에이전트의 Testcontainers 컨테이너 때문에 guard 종료코드 6이 반복), 스택 기동 11:37, 측정 11:40~12:10(30분), 앱 이미지 `atlas-application:ev-f755af03d970`(1차, 2차와 같음)
- 게이트: 사용 run 11건 모두 `CLEAN`(유휴 CPU 7.2~23.6%, 기준 25% 미만), 폐기 0건, 전부 `THROTTLE_OK`(`nr_throttled / nr_periods` 0.002~0.038)
- 시작 호스트 load1: 5.25~10.43(8 이상 4건: baseline-3 9.36, saturate thread 12 첫 run 9.83, thread 6 첫 run 8.87, 위 표기), VM load1 2.35~9.07
- 부하 워밍업: 5회 모두 `STABLE`(4 윈도, 범위 0.029~0.119), `UNSTABLE` 0건. DB worker 경로는 `WARM_PATH=db`로 outbox가 비는 시점만 기다림
- 규칙 밖 판단: thread 3, 6, 12 saturate를 사전 등록 1 run 대신 각 2 run(첫 run이 판정 입력, 둘째는 변동 확인용), 선택 셀(출하 기본값 saturate)은 DB 단계가 창 시작 21분에 끝나 시간 규칙(18분)으로 실행 0건
- 규칙 밖 판단: Kafka 경로 전환 직후 `lag0` 대기가 11.7초에 끝났고 감사 relay가 이전 DB 경로의 감사 행을 처음부터 읽는 구간과 겹쳤을 가능성이 있어 이후 부하 워밍업 4 윈도와 `lag0` 2.6초 확인을 거친 뒤 측정
- 컨테이너 한도: 1차, 2차와 같은 값이며 정본은 README의 컨테이너별 한도 전수 표(broker CFS quota 제거, SUT cpuset 0-7)

### 실행 목록

| run | 경로와 설정 | 호스트 load1 | 결과 |
|---|---|---:|---|
| baseline-1, -2, -3 | DB worker(batch 500, poll 100 ms, worker thread 2), 알림 130건/s + 감사 100건/s 60초 | 7.30, 7.58, 9.36 | 7,800/7,800, 누락 0건, 중복 0건, 전달 지연 p99 0.164, 0.159, 0.142초, probe p99 44.2, 49.6, 15.6 ms |
| dbsaturate | DB worker, 알림 3,000건 5초 주입 | 7.05 | 3,000/3,000, drain 3.8초, μ_db = 3,000 ÷ (5 + 3.8) = 341건/s, p99 5.18초 |
| peak(thread 12) | Kafka(relay + consumer 3대 × thread 4), 같은 도착률 | 7.53 | 7,800/7,800, 누락 0건, 중복 0건, `failed` 0건, p99 0.380초, probe p99 79.3 ms |
| saturate thread 12, 12(재) | Kafka 3 × 4, 알림 3,000건 5초 주입 | 9.83, 6.50 | drain 1.6초와 3.1초, μ = 455건/s와 370건/s |
| saturate thread 6, 6(재) | Kafka 3 × 2 | 8.87, 7.43 | drain 4.5초와 5.7초, μ = 316건/s와 280건/s |
| saturate thread 3, 3(재) | Kafka 3 × 1 | 5.25, 5.27 | drain 9.1초와 9.2초, μ = 213건/s와 211건/s |

- 모든 run의 알림 요청 건수가 기대와 같음(`ev_account` 50,000건), saturate 6 run은 전달 3,000/3,000, 누락 0건, 중복 0건, `failed` 0건
- drain은 `wait`가 1초 간격으로 확인한 값이라 μ에 ±1초 오차(drain 3.8초면 μ 약 320~366건/s)
- baseline의 전달 지연 p99는 `ev_load`가 100 ms마다 한 묶음을 넣는 등간격 도착에서 잰 하한 쪽 값

### 칸별 판정(재실행 3차)

| 칸 | 측정값 | 판정 |
|---|---|---|
| H9′-a DB worker 지연 | baseline 3 run p99 0.164, 0.159, 0.142초(기준 10초 이하), 누락 0건 3 run 모두 | ✓ 결정(가정), DB worker 충족. 위반 0건/3의 95% 상한 63.2%와 양립 |
| H9′-b 지연 비교 | Kafka 같은 창 peak p99 0.380초(충족). DB worker 0.14~0.16초의 약 2.4배. 2차 peak 3 run(0.26, 0.26, 0.31초, 다른 창)도 DB worker보다 높은 값 | 둘 다 충족이라 "지연 동등(승격 근거 0건)". 지연 값은 DB worker 쪽이 낮은 값 |
| H9′-c CPU | 알림 1,000건당 JVM CPU core-초: DB worker 4.78, 3.83, 2.55(범위 2.55~4.78), Kafka 11.32(앱 JVM 2대 0.463 core + consumer JVM 3대 0.950 core, 62.5초 창). 기존 규칙인 앱 JVM `process_cpu_usage` 평균은 DB worker 0.311, 0.241, 0.162 대 Kafka 0.247로 DB worker 범위 안 | ✗(JVM 합 기준 Kafka가 DB worker 범위 최댓값의 2.4배, 평균의 3.0배). 두 규칙이 갈려 JVM 합을 우선(사전 등록 규칙 적용) |
| H9′-d probe | `GET /api/products` p99 DB worker 44.2, 49.6, 15.6 ms 대 Kafka 79.3 ms(최댓값 49.6 ms 초과). 2차 peak 41.8, 50.3, 53.7 ms는 DB worker 범위와 겹침 | ✗(같은 창 규칙). 다른 창 값과 겹쳐 방향 확신도 낮은 편 |
| H9c DB worker 처리율 | μ_db = 341건/s(worker thread 2), Tc_db = 2 ÷ 341 = 5.9 ms. 130건/s에서 ρ_db = 0.38, 예측 위반 0건 | 예측과 baseline p99(10초 이하)의 방향이 일관. 단 사전 가설 "μ_db는 Kafka thread 3의 Tc 14.1 ms에 가까운 값"은 틀림(Tc_db가 2.4배 짧음) |
| H5′ 선형성 | μ(3) = 213, μ(6) = 316, μ(12) = 455건/s(첫 run). μ(6) ÷ (2 × μ(3)) = 0.74, μ(12) ÷ (4 × μ(3)) = 0.53. 재 run 포함 평균은 212, 298, 412건/s로 0.70, 0.49 | ✗(±20% 밖). 2차의 101%는 이전 환경 68건/s 한 점과 우연히 맞은 값이고 같은 창의 3점은 선형이 아님. 효율 e는 thread 6에서 0.70~0.74, thread 12에서 0.49~0.53(1차 clean 창의 0.51과 같은 구간) |
| Tc 가정 | Tc(3 thread) = 3 ÷ 213 = 14.1 ms(15~45 ms 범위 밖, 아래쪽) | 가정 행을 실측으로 교체: Tc 14 ms(thread 3 기준 처리량 역산) |
| 승격 재논의 조건 | baseline 3 run 유효(`CLEAN`, 알림 7,800건 요청). H9′-b "지연 동등", H9′-c ✗, H9′-d ✗ | 선행 측정은 완료, "재논의 조건 불충족". 승격 0건, ✗ 유지 |

### 산식 선형성(thread 수 대 처리율)

| thread(JVM 3대 × concurrency) | μ 첫 run와 재 run(건/s) | 첫 run 기준 e = μ(N) ÷ (N/3 × μ(3)) | consumer JVM 1대당 CPU(load 구간 평균 core) | PostgreSQL CPU(core, cpus 1.25) |
|---|---|---:|---|---|
| 3(× 1) | 213, 211 | 1.00 | 0.27~0.31(cpus 1.0) | 0.69, 0.74 |
| 6(× 2) | 316, 280 | 0.74 | 0.39~0.42 | 0.82, 0.87 |
| 12(× 4) | 455, 370 | 0.53 | 0.50~0.53 | 1.00, 1.03 |

- 필요 thread 수(Little's law, E4~E6): N ≥ λ x Tc = 130 x 0.0141 = 1.8, 즉 thread 2개면 이론상 충분. 따라잡기 여유 기준 162.5건/s(E7)도 μ(3) 213건/s 안
- 규칙 밖 해석: 처리율 증가가 thread 수보다 느린 이유로 CPU 한계 가설의 근거가 약하다는 해석. consumer JVM의 core 사용은 `cpus` 1.0의 0.5 이하(규칙의 0.9 미만이라 "CPU 한계 아님")
- 규칙 밖 해석: 공유 자원 후보는 PostgreSQL(thread 12에서 0.82 core로 cpus 1.25의 80% 이상)이나 이 값은 `ev_load`가 같은 컨테이너에서 도는 주입 구간(5초)의 평균이라 원인 확정 불가
- 규칙 밖 해석: 1/μ = a + b/N에 N = 3과 12를 맞추면 a ≈ 1.7 ms, 상한 약 600건/s이고 N = 6의 예측 3.2 ms는 실측 3.4 ms와 5% 안(추정, 공유 자원 확인 0건)
- 앞 두 창과의 비교: thread 12의 μ는 1차 201~204건/s, 2차 275건/s, 이번 창 370~455건/s로 창마다 크게 다름. 같은 창 안의 비율(e)만 비교 입력으로 사용

### 규칙 밖 판단과 해석 한계

- CPU 비교의 비대칭: Kafka 경로는 감사 100건/s도 relay와 consumer로 처리하나 DB worker 경로는 감사 소비 0건. 감사 비용을 분리한 run이 0건이라 H9′-c의 Kafka 값 11.3 core-초 중 감사 몫은 분리 불가(record 처리 시간 패널 기준 감사 2~3 ms 대 알림 15~21 ms)
- 워밍업 차이: DB worker baseline의 JVM CPU가 run마다 0.60, 0.48, 0.32 core로 내려가 JIT 안정 전 값이 섞인 구조이고 Kafka peak는 JVM 재기동 약 3분 뒤 1 run, 가장 낮은 baseline-3(2.55)와 비교해도 Kafka는 4.4배
- broker CPU: DB worker 경로에서도 broker 3대가 유휴 상태로 합 2.94~3.15 core 사용(cgroup 증가분), Kafka peak는 3.66 core. DB worker 경로에서는 broker 자체가 불필요하나 H9′-c의 JVM 합 규칙에서 제외
- 같은 도착률 비교는 도착 간격이 등간격이라 p99가 하한 쪽, Kafka 쪽은 같은 창 n=1과 다른 창 인용 3 run이라 창 효과 분리 run 0건
- 재 run의 μ가 첫 run과 최대 19%(thread 12: 455 대 370) 다름. 선형성 ✗ 판정은 첫 run과 평균 모두 같은 방향

### 재실행 3차 GUI 증거

- Grafana 패널 6: DB worker baseline 3 run과 dbsaturate 구간 outbox 대기 행(최대 14행, 대부분 0~1행, `failed` 0)
  - ![c4-db-worker-outbox-pending](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1258/c4-db-worker-outbox-pending.png)
  - sha256 `3fe556d3a9bd31f5cc859e66f6cee8543270fdbe80653bc81de7fce62aedc1c8`, 이전 baseline 패널이 No data였던 원인(패널 1, 2는 consumer JVM 지표만 질의)을 이 패널로 해소
- Grafana 패널 7: DB worker 처리량(`sent`, 3 run 각 부하 구간에서 약 130건/s, 마지막 dbsaturate 구간에서 약 160건/s 이상으로 상승)
  - ![c4-db-worker-outcomes-rate](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1258/c4-db-worker-outcomes-rate.png)
  - sha256 `78aa5c2bd78a55397c4bff3e7ef0be5b057107a525ca90ef54f71b88a5635687`
- Grafana 패널 8: 앱 JVM 대 consumer JVM `process_cpu_usage` 평균(DB worker 구간은 앱 JVM만, 11:47:45 이후 Kafka 경로로 전환해 consumer JVM 계열 추가)
  - ![c4-jvm-cpu-db-then-kafka](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1258/c4-jvm-cpu-db-then-kafka.png)
  - sha256 `fb7fd0b3e4e7b1be13907f5932688f009a13595ef7a6a433efe36f3a0b6e6cc4`, 11:47:45 직후 100%는 JVM 기동 구간
- Grafana 패널 1: Kafka peak(thread 12) 구간 consumer group lag(알림 최대 26건, 감사 최대 12건, 11:51:45 이후 0)
  - ![c4-kafka-peak-lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1258/c4-kafka-peak-lag.png)
  - sha256 `fe199f7b6172ae7376923759a72fa0dfde517e9ccf8786932550c453af73e961`
- Grafana 패널 2: Kafka peak 구간 처리량(알림 `sent` 약 130건/s, 감사 `recorded` 약 100건/s)
  - ![c4-kafka-peak-outcomes](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1258/c4-kafka-peak-outcomes.png)
  - sha256 `dfcc549246e877c9cce112dd7640a8be98573e11f570d96abf10f68e4767a110`

### 재실행 3차 판정 요약

- ✗ 승격 재논의 조건 불충족: 같은 도착률에서 두 경로 모두 p99 10초 이하(지연 동등)이고, Kafka 경로의 JVM CPU 합이 DB worker의 3.0배(알림 1,000건당 11.3 대 평균 3.7 core-초)이며 probe p99도 높아 지연과 CPU 모두 Kafka 경로의 우위 근거 0건
- ✗ 산식 선형성: thread 3, 6, 12에서 μ 213, 316, 455건/s(e 0.74, 0.53), 2차의 "산식 101%" 판정은 한 점 우연으로 정정
- ✓ 결정(가정) DB worker 경로: 같은 도착률 p99 0.14~0.16초, 처리율 341건/s(worker thread 2), 알림 130건/s에서 ρ 0.38
- ✓ 결정(가정) Tc 실측 교체: 가정 30 ms 대신 14 ms(thread 3 기준 역산)
- 재검토 조건: 알림 요청이 DB worker μ_db 341건/s(이 호스트) 근처인 약 240건/s를 넘고 DB worker p99가 10초를 넘을 때, 또는 감사 소비를 뺀 Kafka run으로 CPU 비대칭이 해소되는 값이 나올 때

## 재실행 4차 사전 등록(이슈 #1259)

[#1259](https://github.com/Neo1228/ATLAS/issues/1259)의 시나리오 C(P1). 이 절은 측정 run 전에 고정하며 앞 절의 판정 규칙(H1~H9, 재측정, 재실행 2차와 3차)은 변경 0건

### 공백과 범위(4차)

- 공백 1: ADR-0169의 DB worker 근거(처리율 341건/s, 알림 130건/s에서 ρ 0.38)는 하네스 설정(batch 500, poll 100 ms)의 값. 출하 기본값(batch 20, poll 1초)의 DB worker saturate는 3차에서 시간 규칙으로 실행 0건
- 공백 2: Kafka peak는 3차 같은 창 n=1이라 같은 창 안 run 간 변동 측정 0건
- 공백 3: Kafka 경로의 JVM CPU 합에는 감사 relay와 감사 consumer 처리가 섞여 있으나 DB worker 경로는 감사 소비 0건이라, CPU 비교의 비대칭 원인 중 감사 몫의 분리 run 0건
- 이번 창의 셀: 출하 기본값 DB worker saturate(알림 3,000건 5초 주입) 최대 2 run, 같은 창 DB worker baseline(batch 500, poll 100 ms) 1 run, Kafka saturate(thread 12) 1 run, Kafka peak 감사 포함 3 run과 감사 제외 2 run
- 감사 제외 구현: 감사 consumer를 끄는 설정 0건(`NotificationEventConsumer` 한 bean이 알림 listener와 감사 listener를 함께 가짐)이라 제품 코드를 바꾸지 않고 감사 도착률 0건/s로 대체. 감사 relay와 감사 listener의 유휴 poll 비용은 남는 한계
- 범위 밖: 제품 코드와 출하 기본값 변경(측정 결과의 기록만), KIP-848 시험, static membership 시험, 승격 실행, 운영 SLO 주장

### 외부 근거(4차)

열람해 확인한 문장만 인용. 사설 자료는 신뢰 판단을 따로 적음

| ID | 출처 | 유형과 신뢰 판단 | 확인한 내용 | 설정과 규칙에 미친 영향 |
|---|---|---|---|---|
| E24 | [SQRBOK, Queuing Models](https://sqrbok.github.io/content/attributes/queuing/models.html) | 사설. 핸드북 형식 웹 자료, 본문에 문헌(Liu 2011 등) 인용, AI로 문장을 다듬었고 저자가 사실을 확인했다는 고지, 저자 신원 확인 0건이라 신뢰도 중간 | M/M/1에서 R = S / (1 − ρ), 이 핸드북의 rule of thumb은 사용률 약 70%로 곡선이 꺾이는 지점의 왼쪽, 사용률 67% 아래에서 응답 시간이 서비스 시간의 3배 이내 | ρ 0.7 이하 기준의 외부 근거는 이 사설 자료의 rule of thumb 1건뿐. 이슈 판정 기준 ρ 0.7 이하는 이 값과 같으나 공식 자료 근거 0건 |
| E25 | [SQRBOK, Capacity Planning](https://sqrbok.github.io/content/attributes/queuing/applications.html) | 사설. E24와 같은 핸드북 | 자원의 측정 사용률이 70% rule of thumb을 넘는 추세일 때 용량 계획을 다시 하라고 안내. 한 예에서 사용률 75% 목표를 쓰며 70%는 고정 상수가 아님 | ρ 기준 0.7은 가정값이고 0.75 같은 인접 값도 같은 자료에 존재. 판정은 0.7로 고정하되 ρ 0.7 초과 0.75 이하 구간은 "경계"로 표기 |
| E26 | [Spring Framework, Task Execution and Scheduling](https://docs.spring.io/spring-framework/reference/integration/scheduling.html) | 공식 | `@Scheduled(fixedDelay = 5000)`은 직전 호출의 완료 시각부터 주기를 잼 | DB worker 한 사이클 = batch 처리 시간 + poll 간격. 출하 기본값의 이론 처리율을 `batch ÷ (batch × Tc_db + poll)`로 계산 |
| E27 | [Apache Kafka 4.0 문서, Consumer Rebalance Protocol](https://kafka.apache.org/40/operations/consumer-rebalance-protocol) | 공식 | KIP-848의 새 consumer rebalance protocol은 Apache Kafka 4.0부터 GA, `group.protocol=consumer` 설정이 있어야 consumer가 사용, 4.0부터 서버에서 자동 활성화 | 이 스택의 broker는 `apache/kafka:3.9.1`이라 4.0 이전. GA 전 버전이라 KIP-848 시험 생략 |
| E28 | [Apache Kafka 4.0.0 릴리스 공지](https://kafka.apache.org/blog/2025/03/18/apache-kafka-4.0.0-release-announcement) | 공식 | Kafka 4.0은 KIP-848의 GA를 가져옴 | E27과 같은 결론. 3.9.1이 GA 이전 버전임을 두 문서가 함께 뒷받침 |
| E29 | [Apache Kafka 3.9 업그레이드 문서](https://kafka.apache.org/39/getting-started/upgrade/), [KIP-848 Early Access Release Notes](https://cwiki.apache.org/confluence/display/KAFKA/The+Next+Generation+of+the+Consumer+Rebalance+Protocol+%28KIP-848%29+-+Early+Access+Release+Notes) | 공식 | 3.9 문서의 3.7 항목은 새 Consumer Rebalance Protocol의 early access가 있고 프로덕션 환경에는 권장하지 않는다고 기술, 릴리스 노트는 3.7.0이 early access를 포함하며 `group.protocol` 설정으로 켠다고 설명 | 3.9.1 문서에서 GA 표기 확인 0건. 3.9.1 의 KIP-848 상태는 "GA 아님(early access 계열)"까지만 기록하고 3.8, 3.9 각각의 단계 표기 확인 0건 |
| E30 | [Apache Kafka 3.9 Consumer Configs](https://kafka.apache.org/39/configuration/consumer-configs/) | 공식 | `group.instance.id`가 있으면 static member이고 이 ID는 group에 하나만 허용, 기본 assignor는 `[RangeAssignor, CooperativeStickyAssignor]` | 앱은 `NotificationEventConfiguration`에서 `partition.assignment.strategy`를 `CooperativeStickyAssignor`로 명시(코드 확인), `group.instance.id` 설정 0건이라 static membership은 미적용. 이번 창에서 static membership 시험 생략 |

- 열람 0건: KIP-848 GA 이후 4.x 서버와의 호환 상세, 3.8과 3.9 각각의 단계 표기
- 충돌: E24는 사용률 70%를, E25는 같은 자료 안에서 75%를 예로 듦. 기준은 가정이므로 0.7로 고정하고 외부 근거의 한계로 명시
- p99 10초 이하(내부 SLO 가정): 외부 근거 0건. 3차의 SLO 가정과 같은 값이고 재검토 조건은 실제 SLO 정의

### 사전 등록 판정(4차)

가정 수치는 모두 `✓ 결정(가정)`이며 실측으로 대체

- 기준(내부 가정, 이슈 #1259): ρ = λ ÷ μ가 0.7 이하이고 알림 전달 지연 p99가 10초 이하; 둘 다 만족하면 "충족", 하나라도 어긋나면 "위반". ρ가 0.7 초과 0.75 이하이면 "경계"로 따로 표기하되 판정은 위반
- λ: 알림 130건/s(3차와 같은 도착률), μ: 같은 창 saturate의 `3,000 ÷ (5 + drain)`
- 순서: 호스트 잠금 한 번에 `up` → 출하 기본값 DB saturate 1~2 run → 같은 창 DB baseline → Kafka 전환 → Kafka saturate → Kafka peak(감사 포함, 제외, 포함, 제외, 포함 순으로 교차)
- 예측(측정 전 고정): 출하 기본값의 한 사이클은 배치 20건 × Tc_db 5.9 ms = 0.12초 + poll 1초 = 1.12초, JVM 2대(worker thread 2)의 합 약 36건/s. 이 예측은 판정이 아니라 비교 대상(어긋날 가능성 존재)

| 칸 | 가설 | 측정 | 판정 규칙(측정 전 고정) |
|---|---|---|---|
| P-a 출하 기본값 처리율 | 출하 기본값 DB worker의 μ가 알림 130건/s의 ρ 0.7 이하를 지탱 | 출하 기본값(batch 20, poll 1초)의 `dbsaturate` 첫 run, μ_def = 3,000 ÷ (5 + drain), ρ_def = 130 ÷ μ_def. 둘째 run은 변동 확인용 | ρ_def ≤ 0.7이면 충족, 0.7 초과 1 이하이면 위반(경계 표기), 1 초과이면 포화(위반). 둘째 run이 첫 run과 20% 넘게 다르면 규칙 밖 판단으로 기록하고 첫 run 값으로 판정 |
| P-b 출하 기본값 지연 | ρ_def 1 이하일 때만 p99가 queue 누적의 인공물이 아님 | ρ_def ≤ 1이면 출하 기본값 peak 1 run(알림 130건/s + 감사 100건/s 60초)을 같은 창 시간 규칙 안에서 실행해 p99 판정. ρ_def > 1이면 실행 0건 | ρ_def > 1이면 p99는 판정 입력 0건이고 queue 대기 하한 (130 − μ_def) × 60 ÷ μ_def초를 기록(60초 부하 끝에 도착한 요청의 대기, 근사). 이 하한이 10초 이하이면 규칙 밖 판단으로 기록 |
| P-c Kafka 같은 창 | Kafka 경로(thread 12)가 같은 기준을 충족 | `ksat` 1 run으로 μ_k, ρ_k = 130 ÷ μ_k. 감사 포함 peak 3 run의 전달 지연 p99와 누락 | ρ_k ≤ 0.7이고 3 run 모두 p99 ≤ 10초, 누락 0건이면 충족. 한 run이라도 어긋나면 위반 |
| P-d 감사 제외 | 감사 처리 비용이 JVM CPU 비교 차이의 일부 | 감사 제외 peak 2 run(감사 0건/s)의 알림 1,000건당 JVM CPU core-초 x_off, 감사 포함 3 run의 평균 x_on. 감사 몫 = x_on − x_off. 각 run의 p99와 누락도 P-c와 같은 기준 | x_on − x_off가 x_on의 50% 이상이면 "감사가 비대칭의 주원인", 50% 미만이면 "부분 원인"(50%는 이 문서의 가정, 외부 근거 0건). x_off의 2 run이 서로 20% 넘게 다르면 규칙 밖 판단으로 기록하고 두 값 모두 표기 |
| P-e CPU 재판정 | 감사를 뺀 Kafka JVM CPU 합이 DB worker 이하 | x_off 대 같은 창 DB worker baseline 1 run의 x_db(같은 산식, 같은 도착률). 3차의 DB worker 3 run(2.55~4.78)은 다른 창이라 참고 | x_off ≤ x_db이면 ADR-0169 재검토 조건(Kafka JVM CPU 합이 DB worker 이하) 충족. 초과이면 불충족. 이 칸은 같은 창 n=1과 n=2의 비교라 변동 분리 0건 |
| 문서 수정 규칙 | ADR-0169, D-223 수정 여부 | 위 칸 전부 | (가) P-a가 위반이면 D-223과 ADR-0169의 DB worker 처리율 문구에 "batch 500, poll 100 ms 설정 한정, 출하 기본값은 μ_def와 ρ_def"를 추가. (나) P-e가 충족이면 재검토 조건 "충족"으로 갱신. (다) 둘 다 해당 0건이면 ADR-0169 근거 표에만 행을 추가하고 D-223은 수정 0건. D-223의 ✗(승격 기각) 상태는 어느 경우에도 변경 0건(승격 실행은 범위 밖) |

- 규칙에 없는 분기는 결과 절에 "규칙 밖 판단"으로 기록
- 통계: Kafka peak 위반 0건/3의 95% 상한 63.2%, 감사 제외 n=2에서 0건이면 상한 77.6%와 양립. 같은 창 run 수가 작아 "충족"은 이 창 한정의 관측

### 실행 계획과 무효 규칙(4차)

| 순서 | 셀 | run 수 | 우선순위 | 시간 규칙(창 시작 기준) |
|---|---|---:|---|---|
| 1 | 스택 기동(출하 기본값 DB worker 경로), seed 50,000, 부하 워밍업 | 1 | P0 | 제한 0건 |
| 2 | 출하 기본값 DB worker saturate | 2 | P0 | 둘째 run은 창 시작 12분 이후이면 생략 |
| 3 | batch 500, poll 100 ms로 앱 재기동, 부하 워밍업, DB worker baseline | 1 | P1 | 창 시작 18분 이후이면 실행 0건(P-e는 3차 값만 참고로 남음) |
| 4 | Kafka 경로 전환(thread 12), lag 0 대기, 부하 워밍업, `ksat` | 1 | P0 | 제한 0건 |
| 5 | Kafka peak 감사 포함, 감사 제외, 감사 포함, 감사 제외, 감사 포함 | 3 + 2 | P0 | 새 run은 창 시작 38분 이후이면 시작하지 않고 남은 run은 실행 0건. 순서를 고정해 앞의 run이 우선 |

- 창: 잠금 tag `c1`, 목표 사용 35~40분, 잠금 취득은 순번(D, B 다음 C)을 지킴
- 무효와 폐기: 게이트 DIRTY 또는 DISCARD는 폐기 후 같은 셀 재시도(최대 3회), peak의 알림 요청 건수가 7,800건이 아니면 무효, saturate의 알림 요청 건수가 3,000건이 아니면 무효
- 워밍업 `UNSTABLE`(첫 윈도 외)은 규칙 밖 판단으로 기록하고 측정을 계속. 출하 기본값의 DB 경로는 도착률 40건/s의 워밍업 부하가 μ_def 예측(약 36건/s)을 넘는 구성이라 윈도마다 queue가 쌓이는 구조이므로 이 경우 `UNSTABLE`은 예상되며 그 사실을 같은 절에 기록
- 하네스 변경(자기 디렉터리): `window-1259.sh` 추가(재실행 3차의 `window-1257.sh`와 같은 구조, 감사 제외 peak와 단계 시각 기록). 제품 코드 변경 0건
- 증거 계획: Grafana 패널 6과 7(출하 기본값 DB worker의 outbox 대기 행과 처리량), 패널 1과 2(Kafka peak의 lag와 처리량), 패널 8(JVM CPU의 감사 포함 대 제외)

### 다중 DB 변형 K-DB 사전 등록(4차)

메인 에이전트 지시(사용자 질문 반영)로 추가. 같은 창에서 측정하지 않고 두 번째 창에서 측정하며, 이 절은 그 측정 전에 고정

- 질문: ADR-0067 조건 1(consumer가 다른 서비스 또는 DB 소속이라 DB 직접 읽기 불가) 불성립 판정이 "consumer가 같은 account DB를 쓰는 구성" 탓인지. consumer가 자기 PostgreSQL에 inbox와 효과(토큰 발급과 계정 상태 확인에 쓰는 표)를 두고 outbox 원본 DB와 분리되면 DB 간 전달 경계는 Kafka
- 토폴로지 3종(같은 도착률: 알림 130건/s + 감사 100건/s 60초, 같은 앱 이미지, 같은 컨테이너 한도)

| 토폴로지 | 경로 | outbox 원본 DB | inbox와 효과 DB | 이 문서의 측정 위치 |
|---|---|---|---|---|
| T1 단일 DB + DB worker | outbox 행 → 앱 JVM worker → SMTP | `postgres` | outbox 행의 상태가 곧 기록(inbox 0건) | 1창(P-a, P-e의 x_db) |
| T2 Kafka + 같은 DB | outbox → relay → Kafka → consumer JVM → SMTP | `postgres` | `postgres`(같은 DB) | 1창(P-c, P-d), 2창 통제군 |
| T3 Kafka + 분리 DB(K-DB) | T2와 동일 | `postgres` | `postgres-c`(consumer 전용 컨테이너) | 2창 |

- K-DB 구성(`compose.kdb.yaml`): `postgres-c`(1g, cpus 1.0)를 추가하고 consumer JVM 3대의 `ATLAS_DB_URL`만 `postgres-c`로 변경; 앱 코드와 migration 변경 0건. consumer JVM의 Flyway가 `postgres-c`에 같은 스키마를 만들고, consumer가 쓰는 `user_account` 데이터는 앱 DB에서 `pg_dump -a -t user_account`로 복사(consumer가 계정 데이터 사본을 소유한다는 가정이며 실제 운영의 계정 동기화 경로는 구현 0건)
- 한계: 계정 사본은 시드 시점 정적 복사. consumer DB에 쓰는 표는 inbox, 토큰, 이력이며 `postgres-c`가 같은 호스트 CPU를 나눠 사용(cpuset 0-7 공유, 스택 cpus 합 9.0이 README 예산 8.0 초과)
- 외부 근거(열람 확인)

| ID | 출처 | 유형과 신뢰 판단 | 확인한 내용 | 설정과 규칙에 미친 영향 |
|---|---|---|---|---|
| E31 | [Azure Architecture Center, Idempotent Consumer](https://learn.microsoft.com/en-us/azure/architecture/patterns/idempotent-consumer) | 공식 | Kafka를 포함한 대부분 broker는 at-least-once 전달. 키가 없으면 처리와 키 기록을 "single atomic operation"으로 하고 ack. 중복 제거 표지와 부수 효과를 "same transaction"에 쓰는 변형이 Inbox 패턴이며 producer 쪽 Transactional Outbox의 짝. 제3자 API 호출처럼 consumer의 DB 트랜잭션에 참여 못 하는 처리는 in-progress 기록 → 외부 호출 → completed. 중복 제거 표는 공유할 때 consumer 식별자와 메시지 식별자의 복합 키 | inbox는 consumer 쪽 DB에 두는 것이 원자성의 조건이고 원본 DB와 동일할 필요 0건. 이 앱은 이미 consumer 식별자 + `eventId` 복합 유일 제약과 in-progress(lease) → 완료 순서. SMTP는 참여 불가 부수 효과 |
| E32 | [microservices.io, Idempotent Consumer](https://microservices.io/patterns/communication-style/idempotent-consumer.html) | 사설. 저자 Chris Richardson(저서 Microservices Patterns), 패턴 카탈로그 | 처리한 메시지 ID를 데이터베이스에 기록하는 방식으로 consumer를 멱등하게 구성 | E31과 같은 방향. DB 위치 구분의 언급 확인 0건 |
| E33 | [event-driven.io, Outbox, Inbox patterns and delivery guarantees explained](https://event-driven.io/en/outbox_inbox_patterns_and_delivery_guarantees_explained/) | 사설. 저자 Oskar Dudycz(Event Sourcing 도구 Marten 등 기여), 개인 기술 블로그 | 데이터 변경을 메시지 ID 저장과 같은 트랜잭션에서 하면 DB가 연산의 멱등성을 보장 | E31과 같은 방향. 두 DB에 걸친 경우의 설명 확인 0건 |

- 열람 0건: outbox와 별도 소비자 DB의 inbox 설계를 직접 비교한 사설 글(위 3건은 inbox를 consumer 쪽 저장소에 둔다는 일반 설명이며, "원본 DB와 분리하면 무엇이 달라지는가"를 직접 다룬 문장은 확인 0건)
- 이 구성의 원자성 분석(추론이며 측정으로 확인): 원본 DB의 outbox 행 삭제(relay)와 consumer DB의 inbox 기록은 서로 다른 트랜잭션이라 원자성 0건; 그 사이 틈은 relay가 Kafka 발행 뒤 행 삭제 전에 죽는 창이고 같은 이벤트의 재발행 발생. inbox가 consumer DB에 있어도 `(consumer, eventId)`가 같으면 재전달을 막으므로 이 창의 중복은 inbox가 해결 필요; T2와 T3의 구조 차이는 inbox와 토큰 쓰기가 같은 트랜잭션이라는 성질을 유지하는 한 없고, 차이가 나려면 inbox와 효과가 서로 다른 DB 필요(이 변형에서 둘 다 `postgres-c`)

| 칸 | 가설 | 측정 | 판정 규칙(측정 전 고정) |
|---|---|---|---|
| K-a 지연·처리 | T3가 같은 도착률에서 T2와 같은 기준(ρ 0.7 이하, p99 10초 이하, 누락 0건)을 충족 | 2창 T2 peak 2 run(통제군)과 T3 peak 2 run, 각 알림 130건/s + 감사 100건/s 60초, T3의 ρ는 1창 `ksat`의 μ_k로 130 ÷ μ_k를 재사용(T3 단독 saturate 실행 0건) | 4 run 모두 p99 10초 이하, 누락 0건이면 충족. 한 run이라도 어긋나면 그 토폴로지 위반 |
| K-b 중복 제거 | T3의 분리 DB가 중복 메일을 늘리는 정도 0건 | (1) `dup` 각 1 run(알림 1,000건 처리 뒤 같은 record 2회 재발행) (2) `relaykill` 각 1 run(peak 중 relay 앱 JVM `kill -9` → 같은 outbox 행 재발행 창), 중복 메일 수(`duplicate_mails`), consumer `failed` 건수 | `dup`은 메일 증가 0건이고 inbox `duplicate` 결과가 재발행 건수와 일치하면 ✓. `relaykill`은 T3의 `duplicate_mails`가 T2의 `duplicate_mails` 이하이고 누락 0건이면 "T3가 T2보다 중복을 늘리지 않음". 0건 초과는 `failed` 건수와 비교해 원인(SMTP 읽기 timeout 재시도 창 대 relay 재발행 창) 분리 |
| K-c CPU | 분리 DB가 consumer JVM CPU를 변경 | T2 peak 2 run과 T3 peak 2 run의 알림 1,000건당 JVM CPU 합(앱 JVM 2대 + consumer JVM 3대) | 두 값의 차가 T2 두 run의 범위 이하이면 "차이 0건", 초과이면 방향만 기록. DB 컨테이너 CPU는 별도 열(`stack_cores`) |
| 결론 규칙 | 어느 토폴로지에서 Kafka가 정당화되는가 | 1창과 2창 전부 | (가) T1이 기준 충족이면 "T1에서 Kafka 정당화 근거 0건"(1창 P-a, P-e). (나) T3가 기준과 K-b를 충족해도 T1 대비 같은 도착률에서 지연과 CPU 이점이 없으면 "분리 DB 자체가 Kafka의 지연과 처리 이점을 만들지 않음, 정당화 근거는 소유권 분리(consumer가 별도 서비스 또는 DB)에 한정". (다) T3가 K-b를 위반하면 "분리 DB에서 inbox가 효과 중복을 못 막는 창 확인", 이 경우 ADR-0169에 위반 건수를 추가. ADR-0067 조건 1은 "consumer가 다른 서비스 또는 DB 소속"이므로 K-DB는 조건 1을 구성으로 만족시킨 변형이며 이 실험은 그 변형이 추가 이점을 주는지의 측정 |

- 규칙에 없는 분기는 결과 절에 "규칙 밖 판단"으로 기록
- 통계: 각 칸 run 수가 1~2라 0건이어도 사건률 95% 상한 63.2%(n=3)가 아니라 n=2의 77.6%, n=1의 95%와 양립
- 두 번째 창 실행 계획: 잠금 tag `c1`, `acquire c1 55`, 기동(`KDB=1`, consumer가 `postgres`를 쓰는 T2 통제군) → T2 `peak`(감사 포함) 2 run → T2 `dup` 1 run → T2 `relaykill` 1 run → `kdbswitch`(consumer를 `postgres-c`로 전환, 계정 사본 복사, 워밍업) → T3 `peak` 2 run → T3 `dup` 1 run → T3 `relaykill` 1 run. 창 시작 38분 이후 새 run 시작 0건
- 하네스: `compose.kdb.yaml`, `window-1259.sh`의 `kup`, `kdbswitch`, `dup`, `relaykill`, `scenario.sh`의 `relaykill`, `harness.py`의 `EV_INBOX_SERVICE`(inbox 조회 DB 선택). 제품 코드 변경 0건

### 1창에서 못 한 칸의 재시도 사전 등록(4차)

1창 결과(아래 "재실행 4차 결과") 뒤, 2창 측정 전에 고정. 1창의 감사 제외 peak 3회가 다른 에이전트의 Testcontainers 컨테이너(호스트 load1 44.9~50.5)로 게이트 폐기되어 실행 0건이고, 감사 포함 peak는 호스트 load1 25.2에서 1 run

- 2창에 같은 판정 규칙의 P-c, P-d를 다시 넣음: T2 peak를 감사 포함, 감사 제외, 감사 포함, 감사 제외 순으로 4 run. K-DB의 K-a 통제군 2 run과 같은 run을 사용(T2 감사 포함 2 run)
- 1창의 감사 포함 1 run(p99 31.6초, 호스트 load1 25.2)은 오염으로 분류하고 P-c의 n에 합산 0건. 이 분류 규칙(호스트 load1 20 초과이면 시간 판정 제외)은 1창 결과를 본 뒤 고정한 값이라 규칙 밖 판단
- P-e의 같은 창 DB worker x_db는 1창의 2 run(9.11, 6.31)으로 대체하고 2창에서 DB worker 재측정 0건. 두 창의 값을 섞은 비교라 창 효과 분리 0건을 한계로 표기
- 시작 게이트: 3차와 동일. 단 DIRTY 원인이 다른 에이전트의 컨테이너인 경우 같은 셀을 재시도 3회까지 하고 그래도 안 되면 실행 0건

## 재실행 4차 결과(이슈 #1259)

위 "재실행 4차 사전 등록(이슈 #1259)"의 규칙 그대로 판정. 값은 `results.jsonl`의 건수, 시각, cgroup `cpu.stat`에서 계산(원자료는 저장소 밖, 산식은 μ = 알림 건수 ÷ (주입 초 + drain 초)와 JVM CPU core-초 = core × 창 길이 ÷ 알림 건수 × 1,000)

### 창과 게이트(4차 1창)

- 창: 잠금 `c1` 15:02~15:50(48분 사용, 계획 35~40분 초과). 초과 원인은 감사 제외 peak 3회의 게이트 대기(회당 약 3분)와 폐기
- 게이트: 사용 run 6건 모두 `CLEAN`(스택 유휴 CPU 기준), 폐기 3건(`DIRTY`, guard 종료코드 6, 다른 에이전트의 Testcontainers postgres 컨테이너, 호스트 load1 44.9~50.5)
- 시작 호스트 load1: 9.22, 13.13, 9.35, 14.70, 17.58, 25.20(3차의 5.25~10.43보다 높음). 호스트 load1을 폐기 기준에서 뺀 3차 이후 규칙 때문에 `CLEAN`으로 통과한 값이며 이 창의 시간 값은 호스트 오염을 포함
- `THROTTLED`: baseline 2 run(`nr_throttled` 445, 162)과 peak 1 run(512), 나머지는 `THROTTLE_OK`
- 부하 워밍업: 출하 기본값 DB 경로 `STABLE`(4 윈도, 범위 0.043), batch 500 경로 `STABLE`(8 윈도, 범위 0.100, 윈도 4에서 p95 0.97초 스파이크), Kafka 경로 `UNSTABLE`(8 윈도, 범위 1.644). Kafka `UNSTABLE`은 규칙 밖 판단으로 기록하고 측정을 계속
- 앱 이미지 `atlas-application:ev-f755af03d970`(3차와 같음), 제품 코드 변경 0건

### 실행 목록(4차 1창)

| run | 토폴로지와 설정 | 호스트 load1 | 결과 |
|---|---|---:|---|
| dbsaturate-1 | T1 출하 기본값(batch 20, poll 1초, worker thread 2), 알림 3,000건 5초 주입 | 9.22 | 3,000/3,000, drain 89.2초, μ_def = 3,000 ÷ (5 + 89.2) = 31.8건/s, p99 89.7초 |
| dbsaturate-2 | 같은 설정 | 13.13 | 3,000/3,000, drain 84.7초, μ_def = 33.4건/s, p99 86.0초 |
| baseline-1 | T1 batch 500, poll 100 ms, 알림 130건/s + 감사 100건/s 60초 | 9.35 | 7,800/7,800, 중복 0건, 누락 0건, p50 12.2초, p99 18.9초, JVM CPU 1.095 core × 64.9초, `THROTTLED` |
| baseline-2 | 같은 설정 | 14.70 | 7,800/7,800, 중복 0건, 누락 0건, p50 1.40초, p99 3.52초, JVM CPU 0.776 core × 63.4초, `THROTTLED` |
| ksat | T2 Kafka 3대 × thread 4, 알림 3,000건 5초 주입 | 17.58 | 3,000/3,000, drain 15.4초, μ_k = 3,000 ÷ (5 + 15.4) = 147.1건/s, p99 27.7초 |
| peak-on-1 | T2 같은 도착률, 감사 포함 | 25.20 | 7,800/7,800, 중복 0건, 누락 0건, p50 24.1초, p99 31.6초, JVM CPU 1.956 core × 71.5초, `THROTTLED` |
| peak-off-1~3 | T2 감사 제외 시도 3회 | 44.9~50.5 | 게이트 `DIRTY` 폐기 3회, 실행 0건 |

### 칸별 판정(4차 1창)

| 칸 | 측정값 | 판정 |
|---|---|---|
| P-a 출하 기본값 처리율 | μ_def 31.8건/s(둘째 run 33.4건/s, 첫 run과 5% 차이), ρ_def = 130 ÷ 31.8 = 4.1. 사전 예측 약 36건/s에서 7~12% 낮은 값 | ✗ 포화(ρ 1 초과). 출하 기본값은 알림 130건/s 처리 불가. DB worker의 μ 341건/s(batch 500, poll 100 ms)와 약 10.7배 차이 |
| P-b 출하 기본값 지연 | ρ_def > 1이라 peak 실행 0건. queue 대기 하한 (130 − 31.8) × 60 ÷ 31.8 = 185초 | 판정 입력 0건, 하한 185초가 10초를 크게 초과 |
| P-c Kafka 같은 창 | μ_k 147.1건/s, ρ_k = 130 ÷ 147.1 = 0.88(0.7 초과). 감사 포함 peak p99 31.6초(호스트 load1 25.2). 3차의 μ(thread 12) 370~455건/s와 비교해 3분의 1 이하 | 위반이나 오염 분류(호스트 load1 20 초과, 규칙 밖 판단). 판정 입력으로 쓰지 않고 2창 재시도로 이월 |
| P-d 감사 제외 | 감사 제외 run 실행 0건. 감사 포함 x_on = 1.956 × 71.5 ÷ 7,800 × 1,000 = 17.9 core-초 | 판정 0건(실행 0건) |
| P-e CPU 재판정 | x_off 측정 0건. 같은 창 T1 x_db = 1.095 × 64.9 ÷ 7,800 × 1,000 = 9.11, 0.776 × 63.4 ÷ 7,800 × 1,000 = 6.31 core-초. 3차 T1 2.55~4.78, 3차 Kafka 11.3 | 재검토 조건 판정 0건. 참고로 x_on 17.9는 같은 창 x_db의 2.0~2.8배 |
| 문서 수정 규칙 | P-a 위반 | (가) 해당: ADR-0169와 D-223의 DB worker 처리율 문구에 설정 한정과 출하 기본값의 μ, ρ를 추가. (나) 해당 0건. D-223 ✗ 상태 변경 0건 |

### 규칙 밖 판단과 해석 한계(4차 1창)

- T1 batch 500 baseline이 3차(p99 0.14~0.16초)와 달리 18.9초와 3.52초로 5배 차이: 두 run 모두 `THROTTLED`, 앱 JVM 재기동 직후이며 호스트 load1 9.35와 14.70; 원인은 호스트 오염과 JVM 미가열 가설뿐이고 확정 0건; 같은 설정의 두 run이 서로 5배 다르므로 이 창의 T1 batch 500 지연 값은 판정 입력 제외
- 출하 기본값 μ_def 역산: 한 JVM의 한 사이클 = 20건 ÷ (μ ÷ 2) = 1.26초(첫 run), 1.20초(둘째 run). poll 1초를 빼면 batch 20건 처리 0.26초와 0.20초이고 Tc_db 약 13 ms와 10 ms(3차 5.9 ms의 1.7~2.2배, 호스트 load1이 높은 구간)
- 이 결과의 상대 크기: 출하 기본값 μ_def 약 32건/s는 poll 1초 간격이 상한을 거는 구조(batch 20 × 2 JVM ÷ 1초 = 40건/s 이론 상한, 실측 32~33건/s)라 호스트 load에 덜 민감. 반면 batch 500 경로와 Kafka 경로 값은 이 창에서 호스트 오염의 영향이 큼
- 3차(호스트 load1 5.25~10.43)와 이 창(9.22~25.20)의 호스트 부하 차이: 같은 VM을 다른 에이전트의 Testcontainers(Gradle 테스트)가 공유. 측정 창이 잠금으로 보호하는 것은 실험 컨테이너뿐
- 통계: μ_def 2 run의 차이 5%로 ρ_def 4.1(3.9~4.1)은 ρ 0.7 기준과 6배 가까이 벌어져 run 수 증가로 판정이 바뀔 여지 0건. 그 외 칸은 n=1이거나 0건

### 생략한 시험과 근거(4차)

- KIP-848 새 consumer rebalance protocol: 이 스택의 broker는 `apache/kafka:3.9.1`(`compose.kafka.yaml`)이고 E27, E28에서 확인한 GA 시점은 Kafka 4.0; E29는 3.9 문서의 3.7 항목에서 early access와 "프로덕션 환경에는 권장하지 않음"을 확인; 3.9.1에서 GA 아님이라 시험 생략, 재검토 조건: broker 4.x 업그레이드
- static membership(`group.instance.id`): 앱은 `NotificationEventConfiguration`의 `partition.assignment.strategy`를 `CooperativeStickyAssignor`로 명시하고 `session-timeout` 10초, 재분배 실측 12.3초와 14.3초(H3)가 30초 기준 안이라 static membership의 추가 이점 측정 대상 0건. `group.instance.id` 설정은 코드에서 확인 0건이며 시험 생략

### 후속 조정(4차, 메인 에이전트 지시)

- 감사 제외 Kafka run(P-d, P-e): 실행 0건으로 종결, 재검토 조건: 호스트 load1 10 미만에서 감사 제외 peak 2 run과 같은 창 DB worker 1 run을 확보할 수 있는 창
- K-DB: 25분 창 1개, 셀 1개로 축소, 같은 도착률(알림 130건/s + 감사 100건/s)에서 T3(Kafka + 분리 DB) peak 1 run과 `relaykill` 1 run의 중복 메일 건수를 T1(1창의 baseline 2 run)과 비교, T2 통제군은 계획 0건(실제 2창에서 peak 1 run 추가). 다른 에이전트 창이 모두 끝난 뒤 대기열 맨 끝에서 신청, 4시간 안에 잠금이 안 잡히면 실행 0건으로 종결; 위 K-DB 계획의 2창 구성(T2 통제군, dup)은 이 조정으로 대체

### K-DB 결과(4차 2창)

위 "후속 조정(4차, 메인 에이전트 지시)"의 25분 창 1개. 잠금 `c1` 21:19~21:39(20분 사용), 게이트 폐기 0건, 사용 run 3건 모두 `CLEAN`, 시작 호스트 load1 9.74~12.16(1창의 9.22~25.20보다 낮음). 앱 이미지와 도착률은 1창과 같고 `postgres-c`(1g, cpus 1.0)가 추가된 구성

| 토폴로지 | run | 호스트 load1 | 결과 |
|---|---|---:|---|
| T2 Kafka + 같은 DB(통제군, 사전 계획에 없던 값) | peak | 12.01 | 7,800/7,800, 중복 0건, 누락 0건, p50 2.14초, p99 4.16초, JVM CPU 20.6 core-초/1,000건, `THROTTLED`(`nr_throttled` 419) |
| T3 Kafka + 분리 DB | peak | 9.74 | 7,800/7,800, 중복 0건, 누락 0건, `failed` 0건, p50 0.32초, p99 1.38초, JVM CPU 16.1 core-초/1,000건, `THROTTLE_OK`, inbox(`postgres-c`) 알림 7,800건 + 감사 6,000건 `DONE`, 추가 시도 0건 |
| T3 | relaykill(peak 중 20초에 relay를 가진 `application` kill -9) | 12.16 | 7,800/7,800, 중복 0건, 누락 0건, `failed` 0건, p50 0.34초, p99 1.08초, JVM CPU 12.1 core-초/1,000건. 감사 consumer lag가 약 1,100건까지 올랐다가 약 30초 뒤 0(감사 cursor를 쥔 relay 교체), consumer `duplicate` 결과 약 3~4건(3분 구간 증가량의 평균 3.8) |
| T1 DB worker(1창, 다른 창 값) | baseline 2 run | 9.35, 14.70 | 7,800/7,800, 중복 0건, 누락 0건, p99 18.9초와 3.52초(5배 차이로 판정 입력 제외), JVM CPU 9.11, 6.31 core-초/1,000건 |

- DB 컨테이너 CPU(cgroup 증가분 ÷ 창 길이): T2 `postgres` 0.661 core, T3 peak `postgres` 0.329 core와 `postgres-c` 0.341 core(합 0.670), T3 relaykill `postgres` 0.285 core와 `postgres-c` 0.381 core. 앞 두 값을 합친 DB 부하는 T2와 T3가 같은 크기
- Grafana 패널 2와 1(T3 peak와 relaykill 구간): 알림 `sent` 약 130건/s, 감사 `recorded` 약 100건/s, relaykill 구간에서 감사 `recorded`가 약 225건/s로 급증(lag 해소), 감사 lag 최대 약 1,100건

![c6-kdb-peak-relaykill-outcomes](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/c6-kdb-peak-relaykill-outcomes.png)

sha256 `bae661de997e9c3aca84d8827bd62a6d98246411e312d86767c6e098ff229d39`

![c6-kdb-peak-relaykill-lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/c6-kdb-peak-relaykill-lag.png)

sha256 `fd452fd3b6295f3aaa24344abe938269d359acfbefadc05bab38f7a73d673841`

### K-DB 칸별 판정(4차 2창)

| 칸 | 판정 |
|---|---|
| K-a 지연과 처리 | T3 peak, relaykill 모두 p99 1.38초와 1.08초(10초 이하), 누락 0건으로 충족. T2 통제군 1 run도 충족. 사전 계획의 T2 2 run과 T3 2 run보다 run 수가 적어(T2 1, T3 2) 규칙의 "4 run 모두"는 성립하지 않으므로 n 부족으로 "관측 범위 안 충족" 표기 |
| K-b 중복 제거 | `dup` 셀은 25분 창 축소로 실행 0건. `relaykill`: T3 중복 메일 0건, 누락 0건, T2 `relaykill` 실행 0건이라 "T3가 T2보다 늘리지 않음" 비교 불가, T3 단독으로 중복 메일 0건. 0건/1 run의 95% 상한은 95%라 "분리 DB의 inbox가 relay 재발행 창을 막는다"를 일반화하는 근거로 부족 |
| K-c CPU | T2 20.6, T3 16.1과 12.1 core-초/1,000건. 같은 창이지만 T2는 `THROTTLED`라 방향 확신도 낮은 편. 규칙의 "T2 두 run의 범위"는 T2 1 run이라 성립하지 않아 차이 판정 0건 |
| 결론 규칙(어느 토폴로지에서 Kafka가 정당화되는가) | (나) 해당: T3가 기준을 충족해도 같은 도착률에서 T1 대비 지연과 CPU 이점 근거 0건(T1 p99 3.52~18.9초는 오염으로 판정 제외, T1 CPU 6.3~9.1 대 T3 12.1~16.1 core-초/1,000건). 분리 DB 자체가 Kafka의 지연과 처리 이점을 만들었다는 근거 0건. Kafka 정당화 근거는 소유권 분리(consumer가 별도 서비스 또는 DB 소속, ADR-0067 조건 1)로 한정 |

- 분리 DB의 원자성 영향: inbox와 토큰 쓰기는 모두 `postgres-c`라 한 트랜잭션이고, 원본 DB의 outbox 삭제와는 별개 트랜잭션; relay kill로 재발행 가능 창이 생겼으나 `duplicate` 결과 약 3~4건을 inbox가 걸렀고 메일 중복 0건; SMTP는 DB 트랜잭션 참여 불가라 E31의 in-progress → completed 흐름 유지 대상
- 한계: 계정 사본은 시드 시점 정적 복사(실제 계정 동기화 경로 구현 0건), 각 토폴로지 run 수 1~2건, T2와 T3를 같은 스택에서 consumer 재기동으로 전환(JVM 가열 상태가 다름), T1은 1창의 다른 시점 값, 호스트 load1 9.74~12.16, 앞 사전 등록의 T2 `relaykill`, `dup` 셀 실행 0건
- 재검토 조건: consumer를 별도 서비스로 분리하는 설계 확정 시 계정 사본 동기화 경로를 포함해 T2와 T3 각 3 run 이상으로 재측정

### 재실행 4차 GUI 증거

- Grafana 패널 6: 출하 기본값 DB worker의 outbox 대기 행. 알림 3,000건 주입 뒤 최대 약 5,200행에서 약 85~90초에 걸쳐 선형으로 줄어드는 곡선 2개(dbsaturate 2 run)
  - ![c5-db-default-pending](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/c5-db-default-pending.png)
  - sha256 `3ac6c49562d9ef91f1cad73fd93bdd8276098c66cbb15bd568dad70216df4531`
- Grafana 패널 7: 같은 구간의 DB worker 처리량(`sent`). 두 곡선 모두 약 32~33건/s에서 평평(μ_def와 일치)
  - ![c5-db-default-outcomes](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/c5-db-default-outcomes.png)
  - sha256 `53fb65627e774190595ccde17e3241ad5c90f75222f0e5f05a6ead935b4e7ccb`
- Grafana 패널 2: Kafka 경로 saturate(15:33)와 peak(15:35~15:36) 처리량. peak는 감사 `recorded`가 약 100건/s, 알림 `sent`가 최대 약 125건/s
  - ![c5-kafka-outcomes](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/c5-kafka-outcomes.png)
  - sha256 `6e00c45b2cc385fae0d5c3894116ba931142bcf9a54865302968660ab83e7905`
- Grafana 패널 1: 같은 구간의 consumer group lag(알림 최대 약 390건, 감사 최대 약 100건, 15:36:30 이후 0)
  - ![c5-kafka-lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/c5-kafka-lag.png)
  - sha256 `89e955df374c8fd3fdf5521f88773a10d97cd44a0daad2b0bf29eb04164de0ed`

## 재실행 5차 사전 등록(이슈 #1261)

[#1261](https://github.com/Neo1228/ATLAS/issues/1261)의 시나리오 C(P1). 이 절은 측정 run 전에 고정하며 앞 절의 판정 규칙(H1~H9, 재측정, 재실행 2차~4차)은 변경 0건

### 공백과 범위(5차)

- 공백 1: 감사 소비 비용을 뺀 Kafka run은 4차 1창에서 게이트 폐기 3회(호스트 load1 44.9~50.5)로 실행 0건이라 ADR-0169 재검토 조건 "Kafka JVM CPU 합이 DB worker 이하(감사 소비 비용을 뺀 비교)"의 판정 입력 0건
- 공백 2: T2(Kafka + 같은 DB) 대 T3(Kafka + 분리 DB)의 비교는 T2 peak 1 run(`THROTTLED`, `nr_throttled` 419)과 T2 `relaykill` 실행 0건이라 같은 DB에서 relay 재발행 창의 중복 메일 측정 0건
- 공백 3: 같은 창 비교의 run 수가 T2 감사 포함 1 run, DB worker 2 run(다른 창)이라 같은 창 변동 측정 0건
- 이번 창의 셀(순서 고정): T2 기동과 부하 워밍업 → T2 peak 감사 제외 1 → T2 peak 감사 포함 1 → T2 peak 감사 제외 2 → T2 `relaykill` 1 → consumer JVM 정지 뒤 DB worker 경로 전환, 부하 워밍업, DB worker baseline 1
- 순서의 이유: 감사 포함 run을 감사 제외 run 사이에 끼워(off, on, off) 시간 경과에 따른 변동을 양쪽에 분산(E38의 interleaved 측정). DB worker는 consumer JVM 정지 뒤 마지막에 배치해 유휴 consumer JVM의 JVM CPU 합 혼입 차단
- 감사 제외 구현: 4차와 같이 감사 도착률 0건/s(감사 consumer 끄는 설정 0건이라 relay와 유휴 listener 비용은 남음)
- 범위 밖: 제품 코드와 출하 기본값 변경, 승격 실행, T3 재측정(4차 2창 값 인용), 운영 SLO 주장, KIP-848과 static membership(4차에서 생략 사유 기록)

### 외부 근거(5차)

열람해 확인한 문장만 인용. 사설 자료는 신뢰 판단을 따로 적음

| ID | 출처 | 유형과 신뢰 판단 | 확인한 내용 | 설정과 규칙에 미친 영향 |
|---|---|---|---|---|
| E34 | [Linux kernel, Control Group v2](https://docs.kernel.org/admin-guide/cgroup-v2.html) | 공식(커널 문서). `cpu.stat`의 `usage_usec`와 `nr_throttled`를 직접 확인 | `cpu.stat`는 `usage_usec`, `user_usec`, `system_usec`를 cgroup과 하위 cgroup 안 모든 process에 대해 항상 보고하고, `nr_periods`, `nr_throttled`, `throttled_usec` 등은 cpu controller가 켜졌을 때 fair-class scheduler 대상 process만 집계. 시간 단위는 마이크로초 | JVM CPU 합을 컨테이너 cgroup `usage_usec` 증가분으로 계산하는 현 산식(알림 1,000건당 core-초)의 근거. 증가분 ÷ 창 길이 = 사용 core 수 |
| E35 | [Linux kernel, CFS Bandwidth Control](https://docs.kernel.org/scheduler/sched-bwc.html) | 공식(커널 문서) | quota를 다 쓰면 그 period의 나머지 동안 thread가 throttle되고 다음 period에 quota가 충전. `nr_throttled`는 throttle된 횟수, `nr_periods`는 경과한 period 수. CPU 한계에 걸린 application은 `nr_periods`와 `nr_throttled`가 거의 같아지리라 기대 | run마다 `nr_throttled ÷ nr_periods`(기준 0.05)로 `THROTTLED`를 표기하는 현 규칙의 근거. throttle은 CPU 총량이 아니라 지연 쪽에 영향을 주므로 `THROTTLED` run의 지연 값에 꼬리표를 붙이고 CPU 합은 같은 방식으로 계산 |
| E36 | [Apache Kafka 4.1, Design: Message Delivery Semantics](https://kafka.apache.org/41/design/design/) | 공식 | producer가 network 오류를 만나면 오류가 commit 전인지 후인지 알 수 없고, 0.11.0.0 이전에는 응답을 못 받으면 재전송 외 선택이 없어 at-least-once로 전환. 0.11.0.0부터 idempotent producer 옵션이 재전송에 따른 log 중복 항목을 차단(producer ID와 sequence number) | relay가 발행 직후 `kill -9`되면 같은 outbox 행이 재발행될 수 있는 근거(relay 쪽 at-least-once). consumer inbox가 이 중복을 걸러야 하므로 T2 `relaykill`의 중복 메일 수가 그 검증. 이 스택의 relay가 idempotent producer를 쓰는지는 이번에 코드 확인 0건 |
| E37 | [Wikipedia, Rule of three (statistics)](https://en.wikipedia.org/wiki/Rule_of_three_(statistics)) | 사설(백과사전). 문장이 통계 교재 서술과 일치해 산식 확인용으로만 사용 | 사건이 n회 시행에서 0번 나오면 사건률의 95% 신뢰구간은 0에서 3/n. n이 30보다 클 때 좋은 근사. 정확한 경계는 (1 − p)^n = 0.05에서 유도 | 이 문서의 "0건/n의 95% 상한"을 n이 작을 때 정확식 1 − 0.05^(1/n)로 계산: n=1 95.0%, n=2 77.6%, n=3 63.2%. 3/n은 n=1~3에서 과대(3, 1.5, 1.0)라 사용 0건 |
| E38 | [Georges, Buytaert, Eeckhout, Statistically Rigorous Java Performance Evaluation(OOPSLA 2007)](https://users.elis.ugent.be/~leeckhou/papers/oopsla07-stat.pdf) | 학술 논문(저자 Ghent University). 2007년 자료이고 JVM 버전이 지금과 다르나 통계 방법론은 유효 | JIT 컴파일, thread 스케줄링, GC가 run 간 변동의 원인. 표본 n이 30보다 작으면 Student의 t 분포로 신뢰구간을 계산하고, 두 대안의 구간이 겹치면 차이가 무작위 변동일 가능성을 배제 불가. best-of 방식보다 평균과 신뢰구간이 낫다는 주장. 측정 방식의 구분에 back-to-back(`aaabbb`)과 interleaved(`ababab`) 포함 | 같은 창 run이 2 이하라 신뢰구간 계산은 하지 않고 모든 run 값을 그대로 표기, 두 값의 차이를 "겹침" 판정 없이 범위로 비교. 한 시점에 한 대안만 몰아 재는 편향을 피하려 off, on, off로 교차(순서 이유) |

- 열람 0건: 이 스택의 relay의 `enable.idempotence` 사용 여부 코드와 설정 확인(이번 범위 밖, 위 E36의 "확인 0건"), `kafka-1` quota 제거 뒤 broker CPU가 병목에서 벗어난 정도의 외부 근거
- 충돌: E37은 3/n을 말하나 n이 작을 때 정확식과 크게 다름(E37 자신이 n이 30보다 클 때의 근사라고 적음). 정확식 채택, 3/n 표기 사용 0건
- 근거가 모자란 기준: 감사 몫 50%, ρ와 p99 10초는 내부 가정(외부 근거 0건), 4차의 규칙을 그대로 사용

### 외부 근거에 따른 설정과 규칙(5차)

| 항목 | 값 | 연결한 근거 |
|---|---|---|
| JVM CPU 합 | 앱 JVM 2대 + consumer JVM 3대의 cgroup `usage_usec` 증가분 ÷ 알림 7,800건 × 1,000 = 알림 1,000건당 core-초(부하 시작부터 drain 끝까지가 아니라 `scenario.sh`의 부하 구간 창, 4차와 같은 정의) | E34 |
| `THROTTLED` 표기 | `nr_throttled ÷ nr_periods` 0.05 초과이면 그 run에 표기하고 상위 throttle 컨테이너를 기록 | E35 |
| 중복 메일 규칙 | `relaykill`의 중복 메일 0건 초과이면 `failed` 건수와 비교해 원인(SMTP 읽기 timeout 재시도 창 대 relay 재발행 창) 분리 | E36 |
| run 수와 통계 | 모든 run 값을 그대로 표기, 0건/n 상한은 정확식(n=1 95.0%, n=2 77.6%) | E37, E38 |
| run 순서 | off, on, off(교차) | E38 |

### 사전 등록 판정(5차)

가정 수치는 모두 `✓ 결정(가정)`이며 실측으로 대체. 사용 run의 조건: 게이트 `CLEAN`, 알림 요청 건수가 7,800건, 알림 메일 7,800/7,800이 아니면 누락으로 기록

- 도착률: 알림 130건/s + 감사 100건/s 60초(감사 제외 run은 감사 0건/s), 앱 이미지 `atlas-application:ev-f755af03d970`, thread 4 × consumer JVM 3대 = 12 thread(4차와 동일)
- 시간 값 오염 규칙: 시작 호스트 load1이 20 초과이면 그 run의 시간 값은 판정 제외(4차에서 고정한 규칙 그대로, 4차 1창 결과를 본 뒤 정한 값이라 이번에는 사전 고정으로 승계)
- 판정 입력은 `results.jsonl`의 건수, 시각, `cpu_load_window.jvm_cores_sum`, `window_s`, `delay_s.p99`, `probe`, `failed`, `duplicate_mails`
- x = `jvm_cores_sum` × `window_s` ÷ 7,800 × 1,000(core-초 / 알림 1,000건)

| 칸 | 가설 | 측정 | 판정 규칙(측정 전 고정) |
|---|---|---|---|
| Q-a 지연 | T2 감사 제외 run과 DB worker baseline이 SLO 가정(p99 10초 이하, 누락 0건)을 충족 | 감사 제외 2 run, 감사 포함 1 run, DB worker 1 run의 종단 시각 전달 지연 p99(요청 시각 → Mailpit 도착)와 누락 | 각 run이 p99 10초 이하이고 누락 0건이면 그 run 충족. 같은 창 Kafka와 DB worker가 모두 충족이면 "지연 동등(승격 근거 0건)", DB worker만 위반이면 "Kafka 지연 근거 있음", Kafka만 위반이면 "지연 근거 0건". 시작 호스트 load1 20 초과 run은 이 칸에서 제외하고 사유 표기 |
| Q-b CPU 감사 몫 | 감사 소비·relay 비용이 Kafka JVM CPU 합의 일부 | x_off1, x_off2(감사 제외), x_on(감사 포함 1 run) | 감사 몫 = x_on − (x_off1 + x_off2) ÷ 2. 몫이 x_on의 50% 이상이면 "감사가 비대칭의 주원인", 50% 미만이면 "부분 원인"(50%는 4차의 가정). x_off1과 x_off2가 서로 20% 넘게 다르면 규칙 밖 판단으로 기록하고 두 값 모두 표기하며 몫은 두 값에서 각각 계산한 범위. THROTTLED 표기는 CPU 합 판정에서 제외 0건, 기록만 |
| Q-c CPU 재판정(재검토 조건) | 감사를 뺀 Kafka JVM CPU 합이 같은 창 DB worker 이하 | x_off1, x_off2 대 같은 창 DB worker 1 run의 x_db | 두 x_off가 모두 x_db 이하이면 ADR-0169 재검토 조건 "Kafka JVM CPU 합이 DB worker 이하(감사 비용을 뺀 비교)" 충족. 한 run만 이하이면 "경계"(충족 아님). 둘 다 초과이면 불충족. 4차와 3차의 DB worker 값(2.55~4.78, 6.31, 9.11 core-초/1,000건)은 다른 창이라 참고만(규칙 밖 판단: 같은 창 x_db가 이 범위 밖이면 창 효과 가능성으로 기록) |
| Q-d probe | 앱 JVM 응답 지연이 DB worker 이하 | 감사 제외 2 run과 DB worker 1 run의 `GET /api/products` 20건/s p99 | 두 감사 제외 run이 모두 DB worker 이하이면 ✓. 아니면 ✗(기존 H9 규칙). DB worker가 1 run이라 규칙 밖 판단으로 3차 DB worker 3 run 최댓값 49.6 ms(인용)도 함께 적고, 같은 창 값 기준으로만 판정 |
| Q-e 중복 제거(T2 relaykill) | 같은 DB의 inbox가 relay 재발행 창의 중복 메일을 차단 | T2 `relaykill` 1 run(peak 중 20초에 relay를 가진 `application`을 `kill -9`)의 `duplicate_mails`, 누락, `failed`, consumer `duplicate` 결과 증가량 | 중복 메일 0건이고 누락 0건이면 "T2 중복 0건(n=1, 0건/1의 95% 상한 95.0%)". 중복 메일 1건 이상이면 `failed` 건수 이하이면 원인 SMTP 읽기 timeout 재시도 창, 초과분은 relay 재발행 창으로 분리, ADR-0169 계약 3(중복 제거)에 위반 건수 추가. T3(4차 2창, 중복 0건)와의 비교는 "T3보다 늘리지 않음" 여부로 한정 |
| Q-f T2 THROTTLED 대조 | T2 peak 감사 포함의 `THROTTLED`가 호스트 오염이 아닌 구성 한계인지 | 이번 창 T2 3 run의 `nr_throttled ÷ nr_periods`와 상위 throttle 컨테이너, 4차 2창 T2 1 run(419, `THROTTLED`)과 비교 | 이번 창 3 run 중 `THROTTLED`가 몇 run이고 상위 컨테이너가 무엇인지 건수로 기록. 3 run 모두 `THROTTLE_OK`이면 4차 T2 값은 호스트 시점 영향, 모두 `THROTTLED`이면 구성 한계 쪽(둘 다 추정, 확정 0건) |

### 문서 수정 규칙(5차)

- (가) Q-c 충족: ADR-0169 재검토 조건 표 3번째 행의 "Kafka JVM CPU 합이 DB worker 이하" 항목을 "감사 비용을 뺀 비교에서 충족(이슈 #1261, 같은 창 n)"으로 갱신, 측정값 병기, 승격 재논의 조건 판정은 3차 규칙 그대로: 지연 동등이면서 Q-c 충족과 Q-d ✓ 모두 성립할 때만 "재논의 조건 충족", 그 외 "재논의 조건 불충족", D-223은 재검토 조건 문구와 근거 수치만 갱신하고 상태(✗)는 어느 경우에도 변경 0건(승격 실행은 범위 밖)
- (나) Q-c 불충족 또는 경계: ADR-0169 재검토 조건 표의 해당 행과 D-223의 "감사 소비를 뺀 비교는 실행 0건" 문구를 측정값(x_off1, x_off2, x_db, 감사 몫)으로 교체, 재논의 조건 불충족 유지
- (다) Q-e가 중복 메일 1건 이상: ADR-0169 계약 3과 근거 표에 위반 건수와 원인 분리를 추가하고 D-223에 반영
- (라) 위 칸의 실행 0건이 있으면 해당 문구는 "실행 0건"과 이유로 두고 판정 변경 0건
- 규칙에 없는 분기는 결과 절에 "규칙 밖 판단"으로 기록

### 실행 계획과 무효 규칙(5차)

| 순서 | 셀 | run 수 | 우선순위 | 시간 규칙(창 시작 기준) |
|---|---|---:|---|---|
| 1 | T2 기동(`kup 4`), seed 50,000, 부하 워밍업 | 1 | P0 | 제한 0건 |
| 2 | T2 peak 감사 제외 1 | 1 | P0 | 제한 0건 |
| 3 | T2 peak 감사 포함 1 | 1 | P0 | 제한 0건 |
| 4 | T2 peak 감사 제외 2 | 1 | P0 | 창 시작 20분 이후이면 시작하지 않고 실행 0건 |
| 5 | T2 `relaykill` | 1 | P1 | 창 시작 22분 이후이면 시작하지 않고 실행 0건 |
| 6 | consumer JVM 정지, DB worker 전환(`dbafter`), 부하 워밍업, baseline | 1 | P0 | 창 시작 25분 이후이면 5번을 건너뛰고 6번을 먼저 수행(P0 우선) |

- 창: 잠금 tag `c1`, `acquire c1 35`, 25분마다 `heartbeat`, 순번은 시나리오 B 다음, 끝나면 스택 down과 release
- 무효와 폐기: 게이트 `DIRTY` 또는 `DISCARD`는 폐기 후 같은 셀 재시도(최대 3회), 계속 실패하면 실행 0건. 알림 요청 건수가 7,800건이 아니면 무효
- 부하 워밍업 `UNSTABLE`: 상한 14 윈도로 재시도하고 그래도 불안정하면 판정 제외 참고 run으로 기록, 창 폐기 0건(규칙 밖 판단)
- 하네스 변경(자기 디렉터리): `window-1259.sh`에 `dbafter` 단계(consumer 정지, DB worker 전환, 워밍업, baseline) 추가, 나머지 단계와 `scenario.sh`는 4차와 동일. 제품 코드 변경 0건
- 증거 계획: Grafana 패널 8(JVM CPU, 감사 제외와 포함 구간), 패널 1과 2(T2 peak와 relaykill의 lag와 처리량), 패널 7(DB worker 처리량)

## 재실행 5차 결과(이슈 #1261)

위 "재실행 5차 사전 등록"의 규칙 그대로 판정. 값은 `results.jsonl`의 건수, 시각, cgroup `cpu.stat`에서 계산(원자료는 저장소 밖, x = `jvm_cores_sum` × `window_s` ÷ 7,800 × 1,000을 손 계산)

### 창과 게이트(5차)

- 창: 잠금 `c1` 00:42~01:00(18분 사용, 계획 35분 이내), 스택 기동부터 마지막 run 끝까지 약 17분, 게이트 폐기 0건, 사용 run 6건 모두 `CLEAN`(스택 유휴 CPU 8.9~19.9%)
- 시작 호스트 load1: 9.32, 9.69, 12.38, 10.36, 6.30(기록만, 20 초과 0건이라 시간 값 판정 제외 run 0건)
- `THROTTLED`: 6 run 모두 `THROTTLE_OK`(`nr_throttled ÷ nr_periods` 0.006~0.042, 상위는 application과 consumer). 4차 2창의 T2 peak(`nr_throttled` 419, `THROTTLED`)와 달리 T2 3 run이 모두 기준 이하
- 부하 워밍업: T2 경로 `STABLE`(4 윈도, 범위 0.095), DB worker 경로 `STABLE`(4 윈도, 범위 0.028), 상한 14 윈도 재시도 발생 0건
- 앱 이미지 `atlas-application:ev-f755af03d970`, 제품 코드 변경 0건

### 실행 목록(5차)

| run | 토폴로지와 설정 | 호스트 load1 | 결과 |
|---|---|---:|---|
| peak-off-1 | T2(Kafka + 같은 DB) 감사 제외, 알림 130건/s | 9.32 | 7,800/7,800, 중복 0건, 누락 0건, p50 0.115초, p99 0.298초, JVM CPU 1.282 core × 62.8초, x_off1 = 10.32 core-초/1,000건, probe p99 50.5 ms |
| peak-on | T2 감사 포함, 알림 130건/s + 감사 100건/s | 9.69 | 7,800/7,800, 중복 0건, 누락 0건, p50 0.131초, p99 0.477초, JVM CPU 1.330 core × 62.8초, x_on = 10.71, probe p99 69.8 ms |
| peak-off-2 | T2 감사 제외 | 12.38 | 7,800/7,800, 중복 0건, 누락 0건, p50 0.099초, p99 0.246초, JVM CPU 0.752 core × 62.9초, x_off2 = 6.06, probe p99 48.5 ms |
| relaykill | T2 peak 중 20초에 relay를 가진 `application` kill -9 | 10.36 | 7,800/7,800, 중복 0건, 누락 0건, `failed` 0건, p50 0.128초, p99 0.405초, inbox 알림 7,800건 + 감사 6,000건 `DONE`, 추가 시도 0건 |
| baseline(DB worker) | T1 batch 500, poll 100 ms, consumer JVM 정지, 알림 130건/s + 감사 100건/s | 6.30 | 7,800/7,800, 중복 0건, 누락 0건, p50 0.080초, p99 0.185초, JVM CPU 0.635 core × 61.9초, x_db = 5.04, probe p99 37.7 ms |

- 도착 건수: 모든 run에서 알림 요청 7,800건(무효 0건), 모든 run에서 `failed` 0건
- relaykill의 JVM CPU 합(0.689 core × 62.2초 → 5.49)은 한 앱 JVM이 20초에 죽어 창 대부분 1대분만 집계되므로 x 비교 입력 아님
- Kafka 컨테이너 CPU: 모든 T2 run에서 `kafka-1`이 2.4~2.6 core(나머지 broker 0.5~0.8 core), 이 값의 JVM CPU 합 포함 0건. 쿼터 제거 뒤 `kafka-1`이 cpuset 안에서 가장 큰 CPU 사용자

### 칸별 판정(5차)

| 칸 | 측정값 | 판정 |
|---|---|---|
| Q-a 지연 | 감사 제외 p99 0.298, 0.246초, 감사 포함 0.477초, DB worker 0.185초, 누락 0건 모두 | 두 경로 모두 10초 이하이고 누락 0건이라 "지연 동등(승격 근거 0건)". 모든 run이 호스트 load1 20 이하라 제외 0건 |
| Q-b 감사 몫 | x_on 10.71, x_off1 10.32, x_off2 6.06. x_off 두 값이 서로 70% 차이(20% 초과) | 규칙 밖 판단으로 두 값 모두 표기. 몫 = 10.71 − 10.32 = 0.39(3.6%), 10.71 − 6.06 = 4.65(43.4%), 평균 기준 2.52(23.5%). 어느 값에서도 50% 미만이라 "부분 원인". run 간 변동이 몫보다 큼(감사 몫 0.39~4.65는 x_off 두 run의 차이 4.26과 같은 크기) |
| Q-c CPU 재판정 | x_off1 10.32, x_off2 6.06, 같은 창 x_db 5.04 | 두 x_off가 모두 x_db 초과(2.05배, 1.20배)라 불충족. ADR-0169 재검토 조건 "감사 비용을 뺀 비교에서 Kafka JVM CPU 합이 DB worker 이하" 불충족. x_off2가 x_db의 1.20배로 근접하나 n=1 대 n=2라 방향만 기록 |
| Q-d probe | 감사 제외 p99 50.5, 48.5 ms 대 DB worker 37.7 ms. 3차 DB worker 3 run 최댓값 49.6 ms(인용) | ✗(감사 제외 두 run 모두 같은 창 DB worker 초과). 3차 최댓값과 비교하면 48.5 ms는 이하, 50.5 ms는 초과로 갈려 같은 창 값 기준으로만 판정 |
| Q-e T2 relaykill | 중복 메일 0건, 누락 0건, `failed` 0건, p99 0.405초. consumer 알림 lag 최대 32건, 감사 최대 9건 뒤 0 복귀 | "T2 중복 0건(n=1, 0건/1의 95% 상한 95.0%)". T3(4차 2창, 중복 0건)와 같은 0건. consumer `duplicate` 결과의 증가량은 Prometheus 질의 결과가 빈 값이라 측정 0건 |
| Q-f T2 THROTTLED 대조 | 이번 창 T2 3 run 모두 `THROTTLE_OK`(0.027, 0.028, 0.006), 상위는 application과 consumer | 4차 2창 T2 1 run의 `THROTTLED`(419)는 호스트 시점 영향 쪽 추정(확정 0건). 4차 2창에서 T2 대 T3 CPU 비교(20.6 대 16.1과 12.1)의 방향 확신도 낮음 근거였던 T2 THROTTLED는 이번 창에서 재현 0건 |

- ADR-0169 재검토 조건 판정: 위 Q-c 불충족, Q-d ✗, 지연 동등이라 승격 재논의 조건 불충족. 3차 판정과 같은 방향이며 4차에서 "실행 0건"이던 감사 제외 비교는 이번 창의 n=2(같은 창 DB worker n=1)로 채움 완료
- 문서 수정 규칙: (나) 해당. ADR-0169 재검토 표 2행의 "감사 소비를 뺀 비교는 실행 0건" 문구와 D-223의 같은 문구를 측정값으로 교체(D-223 상태 ✗ 변경 0건), (다) 해당 0건(중복 메일 0건)
- 4차 2창 T2 값과의 차이: T2 peak x 20.6(4차 2창, `THROTTLED`)이 이번 창 10.3~10.7(감사 제외 포함, 감사 포함 10.71)의 약 2배. 같은 앱 이미지와 하네스이나 4차 2창 값은 `kafka-1` 한도와 호스트 load1이 다른 시점이라 요인 분리 0건

### 규칙 밖 판단과 해석 한계(5차)

- x_off 두 run이 70% 차이: 첫 run(호스트 load1 9.32)이 기동 직후 첫 측정이고 둘째 run은 앞 run 이후 JIT 가열 상태라는 가설과 호스트 시점 가설이 있으나 확정 0건. 둘째 run이 호스트 load1은 더 높은데(12.38) CPU 합은 낮아 호스트 오염만으로는 설명 불가
- 순서 교차(off, on, off)에도 같은 창 내 단조 감소(10.32 → 10.71 → 6.06 → relaykill 5.49 → DB 5.04)가 보여 가열 정도가 CPU 값을 가르는 교란 가능성(E38의 JIT 변동). 이를 분리하는 run 0건
- DB worker x_db 5.04는 3차 2.55~4.78, 4차 1창 6.31과 9.11 사이이고 4차 값은 오염 구간. 같은 창 값은 n=1
- 앞 판정의 한계: 모든 칸이 n=1~2라 0건/n의 사건률 상한이 큼(n=1 95.0%, n=2 77.6%), `ev_load`와 `psql`이 postgres 컨테이너 안에서 돌아 SUT와 CPU 분리 불가, 도착 간격이 등간격이라 p99는 하한 쪽 값
- consumer `duplicate` 결과 증가량 측정 0건(질의 결과 빈 값, `relaykill` 중 앱 JVM kill로 series가 끊긴 것으로 추정하나 확인 0건). 중복 판정은 Mailpit 수신 주소별 메일 수와 inbox 추가 시도 0건으로 충분

### 재실행 5차 GUI 증거

- Grafana T2 peak 3 run(감사 제외, 감사 포함, 감사 제외) 처리량. 첫 봉우리와 셋째 봉우리는 알림 `sent`만, 가운데 봉우리는 감사 `recorded` 약 100건/s 동반
  - ![c7-t2-peaks-outcomes](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1262/c7-t2-peaks-outcomes.png)
  - sha256 `0cb5e9b9cc1b4d266f5526298ef9823f17b020d3466972454a594fc08b19e915`
- Grafana 같은 구간 JVM `process_cpu_usage` 평균(앱 JVM 대 consumer JVM). 셋째 run의 봉우리가 앞 두 run보다 낮음(x_off2가 낮은 것과 같은 방향)이라 판독
  - ![c7-t2-peaks-jvm-cpu](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1262/c7-t2-peaks-jvm-cpu.png)
  - sha256 `671ad9d7e2d219fd0954a03f0e67416a262a3f6cac2df20685eab33a1e05b497`
- Grafana T2 relaykill 구간 consumer group lag(알림 최대 32건, 감사 최대 9건, 15초 안팎에 0 복귀)
  - ![c7-t2-relaykill-lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1262/c7-t2-relaykill-lag.png)
  - sha256 `ebcb054458ea312d77442dd4680912ff033ae77c36ae15443c5e22d0a114f784`
- Grafana 같은 창 DB worker baseline 처리량(`sent` 약 130건/s)
  - ![c7-db-baseline-outcomes](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1262/c7-db-baseline-outcomes.png)
  - sha256 `354ca899c30a98ad15e3d8388bea4b54abd3db226c6473a23de52e19a871b222`

## 판정

- ✗ Kafka consumer group의 기본 경로 승격 기각 유지(재실행 3차 갱신): 같은 도착률(알림 130건/s + 감사 100건/s)에서 DB worker baseline 3 run은 p99 0.14~0.16초, Kafka peak는 0.38초로 둘 다 SLO 가정(10초 이하)을 충족해 지연 동등, JVM CPU 합은 알림 1,000건당 Kafka 11.3 대 DB worker 2.6~4.8 core-초로 Kafka가 높고 probe p99도 79.3 ms 대 15.6~49.6 ms로 높아 Kafka 경로의 우위 근거 0건, ADR-0169 재검토 조건 중 산식 처리량 80% 이상은 thread 3, 6, 12 같은 창 3점에서 효율 0.74, 0.53(2차 101%는 한 점 우연)이라 불충족으로 정정, 승격 재논의 조건 불충족, 승격 실행 0건
- ✓ 결정(가정) 옵트인 구현 유지(기본 꺼짐): 중복 이벤트 효과 0건(H1, n=3), poison이 partition을 막지 않음(H7, n=2), rebalance 중 중복 0건(H2, n=3, 재실행 갱신), provider 지연과 broker 1대 중지의 누락 0건(H6 n=2, H8)
- ✓ 결정(가정) ADR-0102 outbox 기본 경로 유지(재실행 3차 보강): DB worker(batch 500, poll 100 ms, worker thread 2)의 처리율 341건/s, 알림 130건/s에서 ρ 0.38, 재검토 조건: 알림 요청이 약 240건/s(μ_db 341건/s의 0.7배)를 넘고 DB worker 지연 p99가 10초를 넘을 때
- ✗ 출하 기본값 DB worker(batch 20, poll 1초, 재실행 4차 1창): μ 31.8~33.4건/s, 알림 130건/s에서 ρ 4.1(기준 0.7 이하)이라 위 ADR-0102 보강의 ρ 0.38은 batch 500, poll 100 ms 설정 한정. 출하 기본값을 바꾸는 결정은 범위 밖이라 후속(DB worker 설정 조정)으로 분류
- 감사 제외 Kafka run과 같은 창 CPU 재판정(재실행 4차): 실행 0건(게이트 폐기 3회), ADR-0169 재검토 조건 중 "감사 소비 비용을 뺀 비교"는 판정 0건, 2창 이월
- 감사 제외 Kafka run과 같은 창 CPU 재판정(재실행 5차, 이슈 #1261): T2 감사 제외 2 run x 10.32, 6.06 core-초/1,000건 대 같은 창 DB worker 5.04로 불충족(감사 몫 3.6~43.4%, 부분 원인), 지연 p99 0.25~0.48초 대 0.19초로 동등, probe p99 Kafka 48.5~50.5 ms 대 37.7 ms, T2 `relaykill` 중복 메일 0건(n=1), 승격 재논의 조건 불충족, 승격 ✗ 유지
- ✓ 결정(가정) Kafka 경로 Tc 14 ms(재실행 3차 thread 3 처리율 213건/s에서 역산, 가정 30 ms 교체), 재검토 조건: 실제 알림 SMTP provider 응답 시간 측정
- ADR-0067 조건 1(consumer가 다른 서비스 또는 DB 소속): 불성립(consumer의 토큰 발급과 계정 상태 확인이 account DB를 사용해 C1(데이터 소유권 분리) 부재), 결정 기록 [ADR-0169](../02-decisions/adr/ADR-0169-notification-kafka-consumer-group.md)

## 한계와 후속

- 단일 호스트에 broker 3대와 JVM 5대가 CPU를 공유. 별도 호스트의 절대 처리량은 이 결과에서 도출 불가, 상대 비교와 불변식이 결론
- 사전 등록 n 충족: H1 n=3, H3 n=3, H6 n=2, H7 n=2. H2는 clean run 1건이라 n=1
- 두 번째 창(35분, 이슈 #1255 보충): burst 3회와 rebalance 2회가 모두 시작 load1 11.16~25.08로 폐기, 사용 run 0건. stack을 올린 직후 호스트 load1이 8 아래로 내려오지 않아 burst GUI 증거와 H2 n=3은 실행 0건, 재검토 조건은 stack 기동 뒤 load1 8 미만을 먼저 확보한 창
- baseline에서 consumer 패널이 No data인 원인: 패널 1과 2는 consumer JVM과 Kafka exporter 지표만 질의하고 DB worker 경로는 이 지표를 발행하지 않는 구조. baseline 증거는 패널 6(`atlas_account_notification_pending`)으로 캡처해야 하며 실행 0건
- 재측정에서 못 쓴 것: burst의 GUI 증거는 첫 창 stack을 내리면서 캡처 전에 사라져 재캡처 대상, baseline GUI 증거 0건(consumer 패널은 DB worker 경로에서 No data), Kafka UI 캡처 0건
- 재실행 3차(이슈 #1257): baseline 패널 No data는 패널 6, 7로 해소(위 GUI 증거), 선택 셀(출하 기본값 batch 20, poll 1초의 DB worker saturate)은 시간 규칙으로 실행 0건, 감사 비용을 뺀 Kafka run과 별도 호스트 측정은 실행 0건
- 재실행 4차(이슈 #1259) 1창: 호스트 load1 9.22~25.20으로 시간 값이 오염되어 P-c, P-d, P-e는 판정 0건, 감사 제외 peak는 다른 에이전트의 Testcontainers 컨테이너로 게이트 폐기 3회. 감사 제외 재시도는 실행 0건으로 종결, K-DB는 25분 창 1개 셀로 축소해 2창(20분)에서 실행
- KIP-848과 static membership 시험은 생략(위 "생략한 시험과 근거(4차)"), 재검토 조건: broker 4.x 업그레이드
- 재생성: `load-tests/event-platform/c-notification-consumer/`의 `compose.c.yaml`, `harness.py`, `scenario.sh`. 원자료(lag csv, report json)는 저장소 밖에 두었고 위 표가 정본

## 측정 환경 교정(규칙 밖 판단)

[#1255](https://github.com/Neo1228/ATLAS/issues/1255) 후속 교정. 사용자 지시("잘못된 가상환경이나 리소스 설정으로 진행됐거나 오염된 측정을 전부 교정하고 재실행")에 따라 이 절과 아래 "재측정 계획"을 재측정 run 전에 고정한다. 앞 절의 값과 판정은 변경하지 않고, 새 환경의 재측정이 끝난 뒤에만 갱신한다

- 교정 근거와 컨테이너별 전수 표, 산식, 외부 출처: [load-tests/event-platform/README.md](../../load-tests/event-platform/README.md)
- 교정 대상: 앱 JVM 5대와 Kafka broker 3대, PostgreSQL, mailpit의 컨테이너 한도 0건(앱 JVM 5대는 힙 512 MiB이고 `application`만 힙 지정 0건), Kafka 힙 기본 1 GiB, 시작 게이트의 호스트 load1 의존
- 관측된 영향: 컨테이너 CPU가 먼저 포화(consumer JVM 84~113%씩, broker 약 100~120%씩, PostgreSQL 약 90%)해 효율 0.51을 partition 배정 한계가 아닌 CPU 한계로 추정했고, peak-1 중 `kafka-1`이 `OOMKilled=true`(exit 137), clean 창의 Kafka 경로 전달 지연 p99가 60 s대(61.6, 60.4 s)
- 이 스택 한도 합: 메모리 9,216 MiB(예산 10,547 MiB의 87.4%), cpus 8.0(VM 10 CPU의 80%, mailpit 제외)

### 자원 한도 교정(이전 → 이후)

| 컨테이너 | 이전 | 이후 | 이유 |
|---|---|---|---|
| Kafka broker 3대 | 한도 0건, 힙 기본 1 GiB(관측 약 1.0 GiB씩) | 힙 512 MiB, 960m, cpus 0.75 | `kafka-1` OOMKilled 원인 후보(한도 0건과 VM 메모리 경쟁)를 한도로 정리 |
| PostgreSQL | 한도 0건 | 1g, cpus 1.25 | 관측 CPU 약 90%, cpus 합 8.0에 맞춤 |
| mailpit | 한도 0건 | 512m | `MP_MAX_MESSAGES=0`이라 메일 무제한 보관 |
| application | 힙 지정 0건, 한도 0건 | 힙 512 MiB, 960m, cpus 0.75 | 앱 JVM 5대 힙 통일 |
| application-2 | 힙 512 MiB, 한도 0건 | 힙 유지, 960m, cpus 0.75 | 관측 약 0.7 GiB가 한도 안 |
| consumer-1, 2, 3 | 힙 512 MiB, 한도 0건 | 힙 유지, 960m, cpus 1.0 | 관측 약 0.6 GiB, 측정 대상이라 cpus를 앱보다 높게 |
| kafka-ui | 상시 기동 | profile 분리 | 측정 중 544 MiB 절감 |

### 시작 게이트 교정(사전 등록 규칙 변경)

| 항목 | 이전 | 이후 | 바꾼 이유 |
|---|---|---|---|
| 폐기 기준 | 시작 호스트 load1 8 미만(최대 180초 대기, 못 넘기면 폐기, 종료코드 3) | (가) 스택 기동 전 호스트 load1 기준선 8 미만(`run-gate.sh pre`), (나) 시드 뒤 부하 워밍업(알림 40건/s와 감사 40건/s 15초 윈도 반복, 첫 윈도 폐기, 3 윈도 안정), (다) `scenario.sh` 시작 시 guard 종료코드 0과 스택 유휴 CPU 합이 VM CPU의 25% 미만, 못 넘기면 폐기(종료코드 3) | 폐기 11건(시작 9.10~17.52)의 원인(자기 스택 잔여 부하 대 호스트 부하)을 분리한 기록 0건 |
| 워밍업 | 워밍업 기록 0건 | 부하 하에서 15초 윈도 반복, 첫 윈도 폐기, 3 윈도 p95 안정(범위 0.15 이하, 기울기 0.05/윈도 이하), 안정 판정의 범위값이 그 창의 A/A 노이즈 하한 | 고정 시간 대기는 부하가 없어 JIT, cache, connection pool 미가열 |
| CPU throttle | 기록 0건 | run마다 컨테이너 `cpu.stat`의 `nr_throttled` 증가량 기록(`run-gate.sh end`), 비율 0.05 초과 시 THROTTLED 표기 | `--cpus`는 CFS quota라 throttle이 꼬리 지연을 유발 |
| CPU 분리 | SUT와 부하 생성기가 같은 CPU | SUT cpuset 0-7, 부하 생성기 cpuset 8-9 | 부하 생성기와 SUT의 CPU 경쟁 제거 |
| 호스트와 VM load1 | 폐기 기준(호스트) | 기록만(결과 JSON의 `load1_start`, `vm_load1_start`, 새 `gate` 줄) | 위와 동일 |
| 구현 | `scenario.sh`의 load1 반복문 | `run-gate.sh start` 호출, 폐기 시 JSON에 `gate_rc`와 `gate` 줄 | |

- 한계: guard는 컨테이너만 보므로 호스트 쪽 프로세스의 부하는 관측 밖, 호스트 load1이 높은 채 통과한 run은 결과 표의 `host_load1` 별도 열에 기록

### 이전 결과에 주는 영향

| run 집합 | 이전 환경 | 분류 | 조치 |
|---|---|---|---|
| 1차 실행 목록 15행(시작 load1 7.5~70 이상, baseline과 saturate(12 thread)를 뺀 13행이 12 초과) | 한도 0건, 오염 | 오염(시간 값은 맥락용, 건수와 불변식만 판정에 사용) | 건수 칸은 clean 창 값으로 대체됨, 시간 칸은 C-1과 C-2 |
| peak-1(`kafka-1` OOMKilled) | 한도 0건 | 폐기 유지, 원인은 한도 0건과 VM 메모리 경쟁 | C-1의 peak(ρ < 1)로 대체 |
| broker-1(PostgreSQL 비정상 종료, 호스트 load 70 이상) | 무효 | 무효 유지 | 생략(범위 밖 결정): broker |
| clean 창 사용 run 13개(시작 호스트 7.27~7.99, VM 2.17~8.72): dup 2, kill9 1, rebalance 1, poison 1, broker 1, burst 1, peak 2, baseline 2, saturate 2 | 한도 0건, 시작 조건에 guard와 유휴 CPU 기록 0건 | 재실행 대상(자원 설정 어긋남) | C-1과 C-2(dup, kill9, broker, poison은 생략) |
| clean 창 폐기 run 11건(시작 9.10~17.52) | 폐기 | 폐기 유지 | C-1과 C-2에서 대체 |
| H4 peak 지연 p99 61.6 s, 60.4 s, H9 처리량 99건/s 대 195건/s | CPU 포화 구간 | 재실행 대상: 시간 값이 자원 한도에 직접 의존 | C-1의 peak(ρ < 1, H4)와 C-2의 baseline(H9), 판정 유지 여부는 재측정 뒤 결정 |
| H5 인스턴스 산식(실측 Tc, 효율 0.51) | CPU 포화 | 재실행 대상: Tc가 CPU 한도에 의존 | C-1의 saturate |
| burst 알림 48,000건 clean run(lag 0까지 289.4초) | CPU 포화 | 재실행 대상, GUI 증거(burst Grafana) 재촬영 포함 | C-2 |
| 중복 메일 원인 분리(rebalance 중복 0건, burst 중복 0건) | 건수 불변식 | 유지, 판정 칸 H2는 n=1이라 n=3 보강 | C-1과 C-2의 rebalance 3(H2 n=3) |

## 재측정 계획

앞 절 "재측정 사전 등록"의 칸, 판정 규칙을 기본으로 하되 도착률은 아래 ρ 규칙으로 바꾼다. 값은 새 표로 따로 적고 이전 표와 합산하지 않는다. 정확한 명령, 잠금 tag, 25분마다 `measure-lock.sh heartbeat`, 캡처 목록은 [load-tests/event-platform/README.md](../../load-tests/event-platform/README.md)의 "재실행 창 순서" 절이 정본. 비판 검토 결과 약 10개 창, 402분으로 축소(이전 14개 창, 725분)

| 창 | 항목 | run 수 | 예상 소요(분) | 우선순위 | 근거 |
|---|---|---:|---:|---|---|
| C-1 | 기동, 시드 14, 부하 워밍업 6, saturate 2(μ 측정과 재현) 5, peak ρ < 1 3 11, rebalance 2 9, 게이트 1 | 7 | 46 | P0 | run당 saturate 1.05분, peak 2.2분, rebalance 2.7분(이전 결과 파일 시각 중앙값) + 게이트와 reset 1.5 |
| C-2 | 기동, 시드, 부하 워밍업 19, burst 1과 GUI 14, rebalance 1 4.5, 경로 전환 3, baseline 2 5 | 4 | 45 | P0 | burst 7.7분 + 캡처 5, baseline 1.5분 + 1.5 |

- 필요한 창: 2개, 합계 91분(영역 기본 80 + 신규 11)
- 이전 peak의 문제: 알림 200건/s + 감사 300건/s로 도착 500건/s 대 처리 99~195건/s, 즉 ρ > 1이라 전달 지연 p99 61.6초와 60.4초는 대기열 누적이 run 길이(60초)에 비례한 값
- ρ 규칙: 교정 환경에서 saturate(3대 × thread 4)로 처리율 μ를 먼저 측정, 알림 λ = 0.5μ와 감사 100건/s에서 peak 3회, rebalance 3회(C-1 2 + C-2 1), baseline 2회를 같은 도착률로 측정
- ρ 확인: 부하 구간 마지막 30초의 consumer lag 증가 0이면 ρ < 1, 증가하면 λ × 0.7로 재실행, burst는 의도된 과부하(ρ > 1)로 유지
- 규칙 밖 판단: H4의 p99 10초 기준은 그대로 두고 도착률을 "200건/s"에서 "측정한 μ의 절반"으로 바꿈, 200건/s가 처리 가능한지는 μ 측정 값(saturate)으로 별도 기록
- 한계: 도착 간격이 등간격(`ev_load`가 100 ms마다 한 묶음 commit)이라 포아송 도착보다 대기열 지연이 낮게 나옴, 그래서 ρ < 1의 p99는 하한 쪽 값. thread 3 saturate는 이전 값(약 68건/s) 인용, 재측정은 thread 12 한 점
- lag 해석: watch 표본 1초의 offset lag는 시간 지연을 반영하지 않으므로 판정은 전달 지연(`delivery_delay_s`, 요청 시각부터 Mailpit 도착까지)과 처리율을 우선
- 해석 한계: rebalance 3회 모두 중복 0건이어도 사건률 95% 상한 63.2%와 양립(H2 ✓ 결정(가정)의 근거 강도). `ev_load`는 postgres 컨테이너 안에서 돌아 SUT와 CPU 분리 불가
- 판정 변화 가능성: H4, burst의 ✗가 뒤집히면 ADR-0169와 D-223의 판정과 재검토 조건 행을 재측정 결과로 갱신
- 생략(범위 밖 결정): kill9 3, broker 2, poison 2, dup 3(예상 36분), 이유는 건수와 불변식 칸이라 환경 비의존이고 이전 clean 창에서 성립, dup은 통합 테스트로 대체(대조 0건)
- 생략 재검토 조건: H3, H6, H7 판정이 흔들리는 run이 P0 창에서 나올 때
- 검증: `docker compose config -q`로 C 스택 구문 통과(실행 0건), `scenario.sh` 구문 검사와 게이트 스크립트 스텁 시험 통과, 스택 기동과 측정 run 0건, 위 소요 시간은 이전 창 결과 파일의 시각에서 환산한 예상값

## 검증 상태

- 측정: 첫 측정은 위 표의 `사용` 열 기준, 재측정 사용 run 13개 전부 시작 호스트 load1 8 미만, 폐기 run 11건(시작 load1 9.10 이상)은 판정 제외; 재실행 3차(이슈 #1257)는 사용 run 11건 모두 `CLEAN`과 `THROTTLE_OK`, 폐기 0건, 시작 호스트 load1 5.25~10.43(8 이상 4건 표기), 창 안 시작 게이트 대기 10분은 다른 에이전트의 Testcontainers 컨테이너 때문
- 테스트: `NotificationEventKafkaIntegrationTest` 4건, `AccountNotificationOutboxIntegrationTest` 추가 2건 포함 9건 3회 연속 통과, 이 재측정에서 코드 변경 0건
- 계산: 처리량 99건/s, 195건/s, 68건/s, 140건/s, Tc 44 ms, 효율 0.51은 run JSON의 건수와 시간에서 역산(손 계산, 스크립트 출력 아님); 3차의 μ = 3,000 ÷ (5 + drain), 알림 1,000건당 JVM CPU core-초 = (앱과 consumer 컨테이너 cgroup `usage_usec` 증가분 ÷ 창 길이) × 창 길이 ÷ 7,800 × 1,000, 효율 e = μ(N) ÷ (N/3 × μ(3))를 `results.jsonl`에서 손 계산(스크립트 출력 아님)
- 가정: Tc 30 ms는 실측 44 ms와 ±50% 이내라 유지, burst 배율과 이벤트 크기는 이번에도 실측 대체 0건; 3차에서 Tc 가정 30 ms는 실측 14 ms로 교체, SLO 가정(p99 10초 이하)은 외부 근거 0건
- 한계: Kafka 경로와 DB worker 경로를 서로 다른 stack에서 측정해 stack 기동 차이를 통제 0건, 호스트 uptime load1은 다른 프로젝트 컨테이너 때문에 7.3~8 근처에서만 시작할 수 있었던 구조; 3차는 감사 소비 비용을 분리한 Kafka run 0건, Kafka peak 1 run(같은 창)과 다른 창 인용 3 run, 외부 근거 표 23건은 열람 확인이고 인용 문장 확인에 실패한 자료 3건(Uber, Brandur, 2ndQuadrant)은 표 밖
- 재실행(이슈 #1255): C-1과 C-2 사용 run 13건 모두 `CLEAN`, `THROTTLED` 13건(`kafka-1` quota), μ, p99, 처리량 대비율은 `results.jsonl`의 `drain`, `delay_s`와 위 산식으로 계산(μ = 3,000 ÷ (5 + drain), 예측 대비 = μ ÷ (68 × 4)); 2차(broker quota 제거)는 사용 run 7건 모두 `CLEAN`과 `THROTTLE_OK`(0.003~0.019), μ 275건/s, burst lag 0 42.2초, 예측 대비 101%를 같은 방식으로 계산, 중단한 137건/s 설정 2 run은 판정 제외; 재실행 4차(이슈 #1259) 1창: 사용 run 6건 모두 `CLEAN`, 폐기 3건(`DIRTY`, 호스트 load1 44.9~50.5), 시작 호스트 load1 9.22~25.20으로 시간 값은 오염 포함; μ_def = 3,000 ÷ (5 + drain), x = core × 창 길이 ÷ 7,800 × 1,000을 손 계산(스크립트 출력 아님); SLO 가정(p99 10초 이하)과 ρ 0.7 기준은 외부 근거가 사설 자료 1건(E24)이라 가정; 감사 제외 run, K-DB 변형, 2창은 실행 0건; K-DB 2창(이슈 #1259): 사용 run 3건 모두 `CLEAN`, 폐기 0건, 시작 호스트 load1 9.74~12.16, JVM CPU core-초/1,000건과 DB core는 cgroup 증가분에서 손 계산(스크립트 출력 아님), T2 relaykill·dup 실행 0건, 계정 사본은 정적 복사; 재실행 5차(이슈 #1261): 사용 run 6건 모두 `CLEAN`과 `THROTTLE_OK`(0.006~0.042), 폐기 0건, 시작 호스트 load1 6.30~12.38, x = `jvm_cores_sum` × `window_s` ÷ 7,800 × 1,000을 `results.jsonl`에서 손 계산(스크립트 출력은 요약 helper), 감사 몫 3.6~43.4%와 x_off 두 run 70% 차이는 n=2 한계, consumer `duplicate` 결과 증가량 측정 0건, Grafana 4장은 `read`로 확인하고 `evidence-check.py` 통과 뒤 게시
