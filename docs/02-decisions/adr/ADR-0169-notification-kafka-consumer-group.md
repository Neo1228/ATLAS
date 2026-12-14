# ADR-0169: 알림·감사 consumer 승격 기각, 옵트인 유지

- 상태: Accepted(기본 경로 승격 기각 [D-223](../../00-governance/decision-log.md), 옵트인 구현 유지, `atlas.notification.consumer.enabled` 기본 꺼짐; 사용자 승인 전 에이전트 제안, 승인 여부는 확인하지 못함)
- 날짜: 2026-12-11
- 관련 결정: [ADR-0102](ADR-0102-account-notification-outbox-and-audit-stream.md), [ADR-0067](ADR-0067-event-log-kafka-relay.md), [ADR-0143](ADR-0143-kafka-ha-and-buffer.md), [ADR-0163](ADR-0163-service-split-scoring-and-saga-pattern.md), [ADR-0128](ADR-0128-outbox-autovacuum-and-partition-decision.md)
- 근거: [EXP-191](../../03-experiments/EXP-191-notification-consumer-group-inbox.md), 이슈 [#1252](https://github.com/Neo1228/ATLAS/issues/1252), 상위 [#1249](https://github.com/Neo1228/ATLAS/issues/1249)

## 문제

- 알림 outbox와 감사 로그의 소비 주체는 앱 JVM의 worker(ADR-0102). Kafka consumer group으로 별도 JVM에 분리하면 장애 영향 범위가 줄고 중복 효과가 0이 되는지 측정 이력 0건
- ADR-0067 조건 1(consumer가 다른 서비스·DB 소속이라 DB 직접 읽기 불가)의 성립 여부 재확인

## 결정

1. ✗ **Kafka consumer group을 기본 경로로 승격하지 않음**. DB outbox worker(ADR-0102)가 기본 경로로 유지
2. ✓ 결정(가정) **옵트인 구현 유지, 기본 꺼짐**: `atlas.notification.relay.enabled`, `atlas.notification.consumer.enabled` 기본 `false`(재검토 조건은 아래 표)
3. ✓ 결정(가정) **구현 계약 고정**(EXP-191 H1, H7, H8로 확인한 범위)
   - 순서: inbox claim → 토큰 발급과 SMTP 전송 → inbox 완료 → offset commit(수동 commit, 자동 commit 끔)
   - 중복 제거: `event_inbox` `(consumer, event_id)` 유일 제약. 알림 `eventId`는 `accountId:purpose:requestedAt(마이크로초)`라 같은 outbox 행의 재전송도 같은 값
   - 실패 경로: 재시도 3회(처음 포함, backoff 1초에서 두 배, 상한 10초), 재시도해도 같은 실패(깨진 payload, 없는 계정, 모르는 schemaVersion)는 즉시 `<topic>.dlq`, 다른 consumer 처리 중인 이벤트(inbox 임대 30초)는 2초 간격 대기
   - 감사: `domain_audit_event`를 ADR-0067과 같은 xmin 안전 cursor로 relay(`domain_audit_event_relay_cursor`, V42). 감사 consumer의 효과는 inbox 기록
   - JVM 역할 분리: 앱 JVM은 relay, consumer JVM은 consumer. relay를 켠 JVM은 `atlas.account.notification.worker.enabled=false`로 DB worker를 꺼 같은 행을 둘이 가져가지 않게 함
4. **새 Gradle 모듈과 별도 DB 만들지 않음**: consumer가 토큰 발급(`account_action_token`)과 계정 상태 확인에 account 표를 쓰므로 DB를 가르면 분산 transaction이 필요. ADR-0163 C1(데이터 소유권 분리) 부재가 그대로. 새 표 2개는 `app platform`으로 manifest에 등록
5. **ADR-0067 조건 1 재검토 결과: 불성립**. 알림 consumer는 같은 PostgreSQL을 사용하는 같은 도메인 데이터를 다룸

## 근거(EXP-191)

| 질문 | 측정 | 결과 |
|---|---|---|
| 같은 이벤트 2회 더 전달 | 1,000건에 2,000건 재발행 | 메일 증가 0건, inbox `duplicate` +2,000건 |
| poison message | 깨진 payload 2 + 없는 계정 3 주입 | DLQ 정확히 5건, 정상 3,000건 처리, DLQ 재발행 3건은 계정마다 메일 1통 |
| provider 지연 초과 | SMTP 응답 8초 지연 30초 | DLQ 16건, 되돌린 뒤 9,000/9,000, 누락 0건, 중복 0건 |
| broker 1대 중지 60초 | peak(알림 200건/s + 감사 300건/s), n=2 | 중복 0건, 누락 0건, 복귀 뒤 lag 0까지 약 75초와 52.6초 |
| `kill -9` | consumer 4 thread, n=3 | 마지막 재배정 로그 14.3초와 12.3초, 누락 0건, 중복 메일 0건과 2건 |
| rebalance 중 중복 | consumer 1대 정지 뒤 추가 | 첫 측정 중복 메일 7건(오염 run), clean 재측정 중복 0건, `failed` 0건 |
| peak 전달 지연 | 알림 200건/s + 감사 300건/s 60초 | 첫 측정 Kafka p99 42.5초 대 DB worker 1.13초, clean 재측정 Kafka p99 61.6초와 60.4초 대 DB worker 5.24초와 1.06초, 교정 환경 재실행(알림 100건/s = μ의 0.5배) Kafka p99 1.01, 1.24, 1.20초 대 DB worker baseline 0.136초와 0.130초(200건/s는 μ 약 202건/s와 같아 실행 0건), 재실행 2차(broker quota 제거, 알림 130건/s = 0.47μ) Kafka p99 0.27, 0.26, 0.31초, 재실행 3차(이슈 #1257, 같은 창에서 알림 130건/s + 감사 100건/s) DB worker baseline 3 run p99 0.164, 0.159, 0.142초 대 Kafka peak p99 0.380초(둘 다 10초 이하) |
| burst(3배 60초) | 알림 600건/s + 감사 900건/s | 첫 측정 lag 0까지 약 327초와 중복 27건(오염, 계정 재사용 오류), clean 재측정 289.4초(목표 120초), 중복 0건, 교정 환경 재실행 184.4초(목표 120초), 중복 0건, 재실행 2차 lag 0까지 42.2초(규칙 120초 이하 충족), 중복 0건 |
| 산식 | Tc 37.5 ms(첫 측정), 44 ms(clean 재측정, 가정 30 ms +47%) | 12 thread 실측 121건/s(첫 측정)와 약 140건/s(재측정), 예측의 38%와 51%, 재실행 μ 201건/s와 204건/s(thread 12), 예측 272건/s(이전 thread 3 값 68건/s × 4)의 74~75%, 재실행 2차 μ 275건/s, 예측 272건/s의 101%(이전 환경 68건/s 한 점 비교), 재실행 3차 같은 창 thread 3, 6, 12의 μ 213, 316, 455건/s(첫 run, 효율 1.00, 0.74, 0.53, 재 run 포함 평균 0.70, 0.49)로 선형성 ✗, Tc 14 ms(thread 3 역산, 가정 30 ms 교체) |

- 첫 측정은 load1 12 초과로 시작한 run이 대부분이었고, 이슈 #1255 재측정은 시작 load1 8 미만 run만 판정에 사용(시간 기준 ✗ 결론 유지)
- 첫 burst 중복 메일 27건은 consumer `outcome=failed` 27건과 일치, clean burst는 중복 0건과 `failed` 0건, 대조군 peak(rebalance 없음) 중복 5건은 `failed` 5건과 일치
- 원인은 SMTP 읽기 timeout 뒤 서버가 이미 받은 메일을 재시도하는 창(부하 포화 때 발생)이고 rebalance 고유 원인 확인 0건; inbox 제약은 이 창을 막지 못하며 DB outbox 경로(ADR-0102 C5)와 같은 창

## 대안과 기각 사유

| 대안 | 판단 |
|---|---|
| A. DB outbox worker 유지(기본) | 선택. 같은 부하에서 전달 지연 p99 1.13초, probe p99 80 ms |
| B. Kafka consumer group 기본 승격 | ✗. 위 표의 clean 재측정 지연 p99 약 60초(DB worker 5.24초 이하), burst 289.4초, 컨테이너 7개 추가(broker 3, consumer JVM 3, topic 생성 1)와 설정 키 19개 |
| C. 별도 consumer JVM + 별도 DB | ✗ 미구현. 계정 표를 가르면 C1 부재로 분산 transaction(ADR-0163) |
| D. DB worker 병렬도 증설 | 이번 범위 밖. 재검토 표 첫 행의 선행 후보 |

## 롤백

- 옵트인 flag가 기본 꺼져 있어 코드 경로 변화 0건. 켠 환경은 `ATLAS_NOTIFICATION_RELAY_ENABLED=false`, `ATLAS_NOTIFICATION_CONSUMER_ENABLED=false`, `ATLAS_ACCOUNT_NOTIFICATION_WORKER_ENABLED=true`
- outbox 대기 행은 relay가 지우기 전까지 DB에 남아 worker가 다시 가져감. Kafka에 이미 실린 이벤트는 consumer가 없으면 72시간 보관(ADR-0143) 뒤 만료
- V42 표 2개는 유지; `flyway_schema_history` 행 삭제 금지; 보관 기간·정리 DDL은 ADR-0128 보류에 따라 추가 0건

## 재검토 조건

| 조건 | 대응 |
|---|---|
| 알림 요청이 peak 200건/s 초과(DB worker 처리율 341건/s는 batch 500, poll 100 ms 설정 한정, worker thread 2, 이 호스트의 0.7배인 약 240건/s 근처; 출하 기본값은 31.8~33.4건/s), DB worker 전달 지연 p99 10초 초과 | DB worker 병렬도(batch, thread) 증설을 먼저 측정, 그 뒤 Kafka 경로 재측정 |
| 출하 기본값 DB worker(batch 20, poll 1초)의 처리율이 알림 130건/s 미만(재실행 4차, 이슈 #1259: μ 31.8~33.4건/s, ρ 4.1) | DB worker 설정(batch, poll 간격) 조정의 측정이 선행. 위 첫 행의 341건/s와 ρ 0.38은 batch 500, poll 100 ms 설정 한정. 감사 소비를 뺀 Kafka 비교는 재실행 5차(이슈 #1261)에서 같은 창 측정: T2 감사 제외 x 10.32, 6.06 대 DB worker 5.04 core-초/1,000건으로 불충족(감사 몫 3.6~43.4%, 부분 원인), 지연 동등, probe p99 Kafka 48.5~50.5 ms 대 DB worker 37.7 ms |
| 재실행 3차 판정(이슈 #1257): peak 전달 지연 p99는 충족(0.26~0.38초, 10초 이하), burst는 충족(42.2초, 2차), 산식 처리량 80% 이상은 같은 창 3점 비교에서 불충족(thread 6에서 0.70~0.74, thread 12에서 0.49~0.53, 2차의 101%는 한 점 우연으로 정정). 같은 도착률 DB worker baseline은 완료: p99 0.14~0.16초(Kafka 0.38초, 지연 동등), 알림 1,000건당 JVM CPU 합 Kafka 11.3 대 DB worker 2.6~4.8 core-초, probe p99 Kafka 79.3 ms 대 DB worker 15.6~49.6 ms | 승격 재논의 조건 불충족, 승격 0건. 재충족 조건: 같은 창에서 thread 수에 비례하는 처리율(효율 0.8 이상) 또는 Kafka 경로의 JVM CPU 합이 DB worker 이하(감사 소비 비용을 뺀 비교 포함) |
| consumer가 account DB 밖 데이터만 쓰는 알림 채널(SMS, 푸시) 추가, 또는 consumer를 별도 서비스 또는 DB로 분리하는 설계 확정 | ADR-0067 조건 1 재평가. 재실행 4차 K-DB(consumer 전용 PostgreSQL, 같은 도착률): 분리 DB 구성도 p99 1.08~1.38초, 중복 메일 0건(relay `kill -9` 포함)이나 T1(DB worker) 대비 지연과 CPU 이점 근거 0건이라 Kafka 정당화는 소유권 분리에 한정(1~2 run 관측, EXP-191) |
| 중복 메일이 사용자 문의로 확인 | SMTP 제공자의 멱등 키 또는 Message-ID 기반 중복 억제 검토. inbox만으로 이 창 차단 불가 |
| `event_inbox` 행 수 1억 초과 또는 표 크기 10 GB 초과 | 보관 기간과 정리 방식 결정(ADR-0128 보류 해제 조건과 함께) |

## 검증 상태

- 측정: EXP-191 사용 run과 오염 run 구분 표, 사전 등록 n 충족 H1 n=3, H3 n=3, H6 n=2, H7 n=2, H2는 clean run n=1
- 테스트: `NotificationEventKafkaIntegrationTest` 4건 + `AccountNotificationOutboxIntegrationTest` 2건 추가, 9건 3회 연속 통과, 구조 테스트 통과
- 가정: Tc 30 ms는 실측 37.5 ms와 ±50% 이내라 유지. burst 배율, 이벤트 크기는 실측 대체 0건
- 한계: 단일 호스트(broker 3 + JVM 5 + PostgreSQL), 오염 run의 시간 값은 참고
- 재측정(이슈 #1255): H2는 ✗ → ✓ 결정(가정), 재검토 조건은 n=3 재실행에서 중복 1건 이상; 앱 JVM CPU 비교와 계정 재사용을 고친 burst는 실행 완료

- 재실행(이슈 #1255, 교정 환경): H4는 도착률 μ의 0.5배 한정 ✓ 결정(가정), H2는 rebalance 3 run 중복 0건으로 n=3 ✓ 결정(가정), burst ✗ 유지, H9 ✗ 유지, 산식 ✗ 유지, 승격 기각(✗)은 유지; 재실행 2차(broker quota 제거): H4 ✓ 결정(가정)(p99 0.26~0.31초), burst ✓ 결정(가정)(42.2초), 산식 ✓ 결정(가정)(101%), H9 ✗ 유지, 승격 기각(✗)은 H9와 운영 복잡도로 유지
- 재실행 3차(이슈 #1257): 같은 도착률 DB worker baseline 3 run과 Kafka peak 1 run, DB worker saturate(μ 341건/s), Kafka thread 3, 6, 12 saturate 각 2 run(μ 213, 316, 455건/s 첫 run), 사용 run 11건 모두 `CLEAN`, H9 같은 도착률 비교 완료(지연 동등, CPU와 probe는 Kafka가 높음), 산식 ✓ → ✗ 정정, 승격 재논의 조건 불충족이라 승격 기각(✗) 유지, 외부 근거와 사전 등록은 EXP-191 "재실행 3차 사전 등록" 참조
- 재실행 4차(이슈 #1259) 1창: 출하 기본값 DB worker saturate 2 run(μ 31.8, 33.4건/s, ρ 4.1)으로 DB worker 처리율 근거가 설정 한정임을 확인, Kafka 감사 제외 run은 게이트 폐기로 실행 0건, KIP-848은 broker 3.9.1에서 GA 아님(GA는 Kafka 4.0, EXP-191 E27~E29)이라 시험 생략, 호스트 load1 9.22~25.20 구간이라 시간 값은 오염 포함
- 재실행 4차 2창(이슈 #1259): K-DB 변형 3 run(T2 1, T3 2), 모두 `CLEAN`, 누락 0건, 중복 메일 0건, 분리 DB가 지연과 CPU 이점을 만든다는 근거 0건, 승격 기각(✗) 유지

- 재실행 5차(이슈 #1261): T2 감사 제외 peak 2 run, 감사 포함 1 run, T2 `relaykill` 1 run(중복 메일 0건, 누락 0건), 같은 창 DB worker 1 run, 사용 run 6건 모두 `CLEAN`과 `THROTTLE_OK`, 시작 호스트 load1 6.30~12.38, CPU 합이 DB worker 초과라 승격 재논의 조건 불충족, 승격 기각(✗) 유지, run 수가 1~2건이고 x_off 두 run이 70% 차이라 방향만 기록
