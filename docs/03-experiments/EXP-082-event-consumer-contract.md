# EXP-082: Kafka 소비자의 중복, 재시작, 브로커 중단 처리

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 질문: [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md)의 소비자 책임(중복 제거, 적용 순서)이 relay가 실제로 쓴 토픽에서 성립하는지
  - 중복 전달의 1회 적용
  - 같은 그룹 두 인스턴스의 리밸런스 후 중복 적용 여부
  - 재시작 시 commit한 offset부터 이어 읽기와 commit 못 한 구간 재전달의 1회 적용
  - 브로커 중단·복구 시 유실과 중복 적용 여부
- 상태: 확인 완료(로컬), 결정적 통합 테스트 4건, 저장소 포함
- 소비자: 테스트 전용 참조 구현([ADR-0076](../02-decisions/adr/ADR-0076-reference-consumer-in-tests-only.md))
- 날짜: 2026-11-25
- 관련: [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [ADR-0076](../02-decisions/adr/ADR-0076-reference-consumer-in-tests-only.md), [EXP-067](EXP-067-event-consumer-contract.md)
- 관련: [EXP-072](EXP-072-kafka-outage-relay.md), [EXP-078](EXP-078-relay-lease-length.md), 테스트 `ReservationEventConsumerKafkaIntegrationTest`

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 18/36 events per test |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Deterministic tests; no load |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 배경

- [EXP-068](EXP-068-stage-evidence-map.md) 6단계 표의 "중복 제거, 다중 프로세스 소비자, 브로커 중단" 행은 "없음"
- [EXP-067](EXP-067-event-consumer-contract.md): DB 안 소비자의 읽기 순서와 cursor만 확인, 중복 제거는 소비자 구현 부재로 미증명
- [EXP-072](EXP-072-kafka-outage-relay.md): relay 쪽 중단 확인(누락 0, 중복은 `pause`에서만), 소비자 부재
- 남은 전제: relay의 중복 허용 설계([ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md))에서 소비자 쪽 중복 제거의 성립 여부

## 방법

- 소비자: `ReservationEventReferenceConsumer`(테스트 소스), `enable.auto.commit=false`
- 적용: 레코드마다 `(workflowId, aggregateVersion)`로 PostgreSQL `INSERT ... ON CONFLICT DO NOTHING`, 1행 삽입 시에만 부수 효과 행을 한 트랜잭션으로 삽입
- commit: 적용 뒤 별도
- 관측: 부수 효과 테이블에 유일 제약 없음, 중복 적용이 행 수로 노출
- 생산 쪽: 실제 `ReservationEventScheduler`, `ReservationEventRepository`, `KafkaReservationEventPublisher`(모의 아님)
- 중복 시나리오: `ReservationEventKafkaIntegrationTest`와 같은 방식으로 첫 묶음 전송 뒤 실패 유도, relay가 같은 묶음 재전송(`FailingAfterSendPublisher`, 이 PR에서 두 테스트가 공유하도록 파일 분리)
- 환경: `postgres:18.6` 1개, `apache/kafka:3.9.1`(KRaft 단일 노드) 1개(Testcontainers, Colima), 클라이언트 `kafka-clients` 4.2.2
- 기반: 테스트마다 새 스키마와 새 토픽, 기반 main `546d8002`
- 입력: workflow의 절반을 RESERVED로 변경, workflow당 이벤트 1~2건

| 테스트 | 토픽 파티션 | 이벤트 수 | 조건 |
| --- | --- | --- | --- |
| `duplicateDeliveryLosesNothingAndEachEventIsAppliedOnce` | 1 | 18 | relay가 첫 묶음 4건을 두 번 전송, 소비자 1개 |
| `twoConsumersInOneGroupNeverApplyAnEventTwiceAcrossARebalance` | 2 | 36 | A 적용 뒤 B 합류, commit 없는 리밸런스 |
| `restartResumesFromTheCommittedOffsetAndRedeliveryAfterACrashIsAppliedOnce` | 1 | 18 | 소비자 3개 순차, commit 뒤 종료와 crash 뒤 재개 |
| `consumerRecoversAfterABrokerPauseWithoutLossOrDoubleApply` | 1 | 18 | 첫 poll 적용 뒤 `docker pause`, 해제 뒤 끝까지 |

- 두 인스턴스 조건: 소비자 A가 둘 다 읽고 적용만 한 뒤 B가 같은 그룹에 합류, commit 없이 리밸런스
- 재시작 조건
  - 1번 소비자: 첫 poll(최대 5건) 적용 후 commit하고 종료
  - 2번 소비자: 이어서 적용만 하고 commit 없이 종료(crash)
  - 3번 소비자: 같은 그룹으로 시작해 끝까지
- pause 조건: poll과 commit은 2초 제한

## 결과

- 실행: 로컬 6회(관측용 출력 줄만 추가, 단언 동일, 빌드 캐시 비활성), 4건 모두 통과
- 원본: 원본 테스트 소스로 1회 통과
- 관측값

| 시나리오 | 이벤트 | 소비자가 받은 전달 | 건너뛴 중복 | 부수 효과 행 |
| --- | --- | --- | --- | --- |
| 중복 전달 | 18 | 22(매 회 같음) | 4 | 18건 각 1행 |
| 두 인스턴스 | 36 | 72(A 50~59, B 13~22) | 36(매 회 같음) | 36건 각 1행 |
| 재시작 | 18 | 3번 소비자 13(5번째 뒤부터) | 5(2번 소비자가 적용만 한 구간) | 18건 각 1행 |
| 브로커 pause | 18 | 18 | 0 | 18건 각 1행 |

- 재시작: 첫 commit 5건, 3번 소비자 첫 레코드는 6번째, committed 앞은 재읽기 0건
- 재시작: 종료 뒤 그룹 commit offset 합 18
- 두 인스턴스: 합류 뒤 A와 B에 파티션 1개씩 분배
- 두 인스턴스: 36건 모두 두 번 전달(처음 A가 읽고, 리밸런스 뒤 commit 부재로 재읽기), 두 번째 전달은 모두 건너뜀
- 두 인스턴스: 다른 인스턴스가 이미 적용한 전달을 거르는 경우 포함
- 브로커 pause: pause 중 commit은 시간 초과(false)로 실패, 소비자는 생존
- 브로커 pause: 해제 뒤 끝까지 읽고 commit이 토픽 끝(18)까지 도달, pause 직후 poll에서 이미 받아 둔 5건의 처리 완료
- 브로커 pause: 확인 대상은 "소비 중단"이 아니라 "commit 중단 뒤 복구"

## 이 테스트가 결함을 잡는가(변이 확인)

- 방식: 운영 코드 무변경, 참조 소비자(테스트 소스)에만 임시 변이, 같은 테스트 실행 뒤 원본 복원과 통과 확인

| 변이 | 결과 |
| --- | --- |
| 중복 제거 제거(`ON CONFLICT` 결과 무시, 부수 효과 항상 기록) | 4건 중 3건 실패(중복 전달, 두 인스턴스, 재시작) |
| offset commit 제거 | 4건 중 2건 실패(재시작, pause) |

- 중복 제거 변이: 재시작 실패 메시지는 `건너뜀 expected 5 but was 0`, pause 시나리오는 재전달이 없어 통과
- offset commit 변이: 재시작은 commit한 offset부터 읽지 않음, pause는 commit이 시간 초과가 아니라 성공으로 표시

## 이 결과가 증명하는 것과 아닌 것

- 증명한 조건: 적용 표시를 PostgreSQL 행(기본 키 `(workflowId, aggregateVersion)`)에 두고 commit을 적용 뒤에 하는 소비자
- 증명한 동작: relay가 만든 중복 전달, 다른 인스턴스로의 파티션 이동, 재시작
- 증명한 동작: commit 못 한 구간의 재전달, commit이 막혔던 브로커 중단에서 유실 없는 1회 적용
- 증명한 계약: 토픽 JSON 필드와 `event-id` header의 소비자 계약성을 이 테스트가 고정
- 미증명: 운영 소비자의 동작, 미구현([ADR-0076](../02-decisions/adr/ADR-0076-reference-consumer-in-tests-only.md))
  - 실제 소비자의 부수 효과가 DB 밖(HTTP 호출, 다른 저장소)이면 적용 표시와 효과의 한 트랜잭션 결합 불가, 이 테스트는 해당 경우 미처리
- 미증명: 같은 workflow 이벤트의 순서 뒤집힘(ADR-0067 한계)과 `aggregateVersion` 재정렬, 입력 미생성, 참조 소비자는 중복 제거만 담당
- 미증명 규모: 파티션 최대 2개, 소비자 2개, 이벤트 18~36건
- 미증명: 부하, 대량 리밸런스, 긴 중단(세션 만료로 소비자가 그룹에서 이탈하는 경우) 미증명
- 미증명: pause는 짧은 구간(commit 시간 제한 2초)만
- 미증명: 브로커 `kill`/재시작, 미시도, `docker pause`만 사용
- 미증명: 소요 시간, 테스트 클래스 28초는 다른 작업이 함께 도는 공유 호스트 값이라 성능 근거 아님
- 미증명: CI 안정성, 로컬 7회 연속 통과가 전부, CI 반복 실행 미증명

## 재현

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_RYUK_DISABLED=true
./gradlew --no-build-cache :Atlas-application:cleanTest :Atlas-application:test --tests 'com.atlas.order.ReservationEventConsumerKafkaIntegrationTest'
```

## 검증 상태

- `측정`: 결정적 통합 테스트 4건, 로컬 6회 연속 통과
- `측정`: 변이 2종, 중복 제거 제거 3건 실패 / offset commit 제거 2건 실패
- `가정`: 토픽 JSON 필드와 `event-id` header의 소비자 계약성
- `설계상 제외`: 운영 소비자(ADR-0076 테스트 전용), DB 밖 부수 효과
- `설계상 제외`: 부하, 대량 리밸런스, 긴 중단, 브로커 kill
