# EXP-067: DB 안 이벤트 consumer 계약 성립 여부

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 질문: [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md)의 consumer 책임(중복 제거, 적용 순서) 이행에 필요한 성질의 성립 여부
- 필요 성질: 읽기 순서, 재읽기 동일성, cursor 단조 증가, consumer group별 독립
- 상태: 확인 완료
- 성격: 결정적 통합 테스트, 저장소 포함(PostgreSQL 컨테이너 1개, 약 9초)
- 날짜: 2026-11-24
- 관련: [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [EXP-061](EXP-061-event-log-fanout-and-replay.md), 테스트 `ReservationEventConsumerContractIntegrationTest`

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | ~9s |
| dataset | 6 workflows |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Deterministic contract test, no load |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 왜 했는가

- 기존 테스트: 이벤트 유실(`ReservationEventReadIntegrationTest`), 상태 변화당 정확히 1건(`ReservationEventTriggerIntegrationTest`), Kafka 전송 실패 후 재전달(`ReservationEventKafkaIntegrationTest`)
- 검증 대상 영역: 같은 그룹 재읽기 결과, 오래된 이벤트로 `advance` 시 동작
- `advance`의 `WHERE (old) < (new)` 가드: 검증 테스트 부재

## 방법

- DB: PostgreSQL 18.6 1대에 Flyway 마이그레이션 적용
- 데이터: workflow 6개 생성 후 상태 변경으로 이벤트 축적
- 성질 (1): `readEvents` 결과의 `event_seq` 증가 순서
- 성질 (2): `advance` 전 같은 그룹 재읽기 시 같은 묶음
- 성질 (3): `advance` 뒤 다음 묶음은 cursor 이후 시작, 기수신 이벤트 재수신 0
- 성질 (4): 오래된 이벤트로 `advance` 재호출 시 cursor 후진 0
- 성질 (5): consumer group별 cursor 독립, 느린 그룹은 전체 이벤트 조회

## 결과

| 성질 | 결과 |
| --- | --- |
| 읽기 순서 | 증가 순서 |
| 재읽기 동일성 | 같은 묶음 |
| 앞으로만 가는 cursor | 오래된 이벤트로 `advance`해도 이동 없음, 지연(lag) 0 |
| 이미 받은 이벤트의 재전달 | 미발생 |
| 그룹별 독립 | 빠른 그룹은 따라잡힘, 느린 그룹은 전부 봄, lag는 이벤트 수와 동일 |

- 테스트 2건 통과

## 이 테스트가 결함을 잡는가 (변이 확인)

- 통과 전용 테스트: 결함 검출 가능성 미증명
- 변이: `ReservationEventRepository.advance`의 단조 증가 가드(`WHERE ... < ...` 두 줄) 임시 삭제 후 같은 테스트 실행
- 결과: 첫 테스트 `cursor did not move backward` 실패(비어 있어야 하는데 이벤트 잔존)
- 가드 복원(git 원본): 통과
- 운영 코드 변경 0
- 범위: 변이는 로컬 한정, 이 PR 변경은 새 테스트 1개와 이 문서뿐

## 이 결과가 증명하는 것과 아닌 것

- 증명: 위 조건에서 DB 안 consumer의 순서, 재읽기, 단조 cursor, 그룹 독립 신뢰
- 증명하지 못한 항목:
  - **중복 제거**: 같은 `event-id` 2회 전달(Kafka 최소 한 번) 미포함
  - 테스트 범위: DB 안 consumer 한정
  - 중복 처리: consumer 구현 책임, 저장소에 consumer 구현 0
  - 서로 다른 workflow 이벤트 간 전역 순서: `(tx_id, event_seq)` 커밋 순서 일치는 [EXP-061](EXP-061-event-log-fanout-and-replay.md)과 `ReservationEventReadIntegrationTest` 담당
  - ADR-0067 명시: 같은 workflow 안에서도 드물게 순서 역전 가능, consumer 대응은 `aggregate_version` 기준 정합
  - 순서 역전 입력: 미생성
  - 동시 다중 consumer 프로세스의 같은 그룹 읽기: 이 테스트는 단일 스레드
  - consumer 처리 중 사망 후 `advance` 이전 재시작: 재읽기 동일성만 확인

## 검증 상태

- 읽기 순서, 재읽기, cursor 단조, 그룹 독립: `측정`(통합 테스트 2건, 약 9초)
- 변이 검출: `측정`(가드 두 줄 삭제 시 첫 테스트 실패, 복원 후 통과)
- 전역 순서: `측정`(EXP-061, `(tx_id, event_seq)`)
- 같은 `event-id` 2회 전달 / 중복 제거: `설계상 제외`(Kafka 최소 한 번, consumer 구현 책임)
- 다중 consumer 프로세스 / 순서 역전 입력: `설계상 제외`(단일 스레드)
- 저장소 consumer 구현: `부재`(계약 테스트만)

## 근거 보강

- 주장: DB 안 이벤트 consumer의 읽기 순서, 재읽기 동일성, cursor 단조 증가, 그룹별 독립 성립; - 측정 환경/표본: PostgreSQL 18.6 컨테이너 1개, workflow 6개, 약 9초, 테스트 2건, 단일 스레드; - 가정: 같은 그룹 재읽기가 같은 묶음, `advance` 가드 `(old) < (new)`가 후진 차단, Kafka 최소 한 번 전달의 중복 제거는 consumer 책임; - 공식/재계산: 용량 공식 미해당; 관측 lag는 빠른 그룹 0, 느린 그룹 이벤트 수와 동일; 변이(가드 두 줄 삭제) 시 첫 테스트 실패로 검출력 확인; - 신뢰도/한계: 결정적 통합 테스트, 같은 `event-id` 2회 전달 / 다중 consumer 프로세스 / 전역 순서 역전 입력 미포함, RPS 주장 미해당; - 연결: outbox / 이벤트 전달 용량 공식은 [capacity-claim-register](../02-decisions/capacity-claim-register.md) §4, EXP-067은 문서별 등록(§5) 대상 외; ## 재현

```sh
./gradlew :atlas-application:test --tests com.atlas.order.ReservationEventConsumerContractIntegrationTest
```
