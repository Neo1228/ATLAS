# ADR-0076: 테스트 전용 참조 consumer

- 상태: Accepted(구현 완료, 테스트 범위 한정)
- 날짜: 2026-11-25
- 관련 결정: [ADR-0067](ADR-0067-event-log-kafka-relay.md), [ADR-0053](ADR-0053-shared-infra-adoption-gates.md)
- 근거: [EXP-082](../../03-experiments/EXP-082-event-consumer-contract.md), [EXP-067](../../03-experiments/EXP-067-event-consumer-contract.md), [EXP-068](../../03-experiments/EXP-068-stage-evidence-map.md)

## 문제

- [ADR-0067](ADR-0067-event-log-kafka-relay.md): 예약 이벤트 Kafka relay, 중복 제거와 적용 순서를 consumer 책임으로 설정
- 저장소 consumer: 부재, 책임 성립 확인 이력 0건
- [EXP-068](../../03-experiments/EXP-068-stage-evidence-map.md) 6단계 표 "중복 제거, 다중 프로세스 consumer, 브로커 중단" 행 "없음"의 이유
- relay 쪽 확인: [EXP-072](../../03-experiments/EXP-072-kafka-outage-relay.md)와 [EXP-078](../../03-experiments/EXP-078-relay-lease-length.md) 문서
- DB 안 consumer 쪽 확인: [EXP-067](../../03-experiments/EXP-067-event-consumer-contract.md)
- Kafka consumer 공백: 중복 전달, 같은 그룹 다중 인스턴스, 재시작, 브로커 중단
- 질문: 가장 단순한 방법의 공백 보완 방식

## 결정

- 범위: 테스트 한정 참조 consumer
- 운영 consumer: 미생성
- 구현: `ReservationEventReferenceConsumer`(`atlas-application` 테스트 소스, 신규 의존성 0건)
  - 적용 단위: `(workflowId, aggregateVersion)`당 1회
  - 적용 표시와 부수 효과: 단일 트랜잭션
  - offset commit: 적용 후 별도 수행(at-least-once)
- 테스트: `ReservationEventConsumerKafkaIntegrationTest`
  - 입력: 실제 relay(worker, repository, Kafka publisher)가 쓴 토픽
  - 불변식 1: 중복 전달 시 1회 적용, 유실 0건
  - 불변식 2: 같은 그룹 두 인스턴스의 리밸런스 후 겹침 적용 0건
  - 불변식 3: 재시작 시 commit offset부터 이어 읽기, 미commit 구간 재전달 1회 적용
  - 불변식 4: 브로커 `docker pause` 후 해제 시 유실과 중복 적용 0건
- consumer 계약 고정: 토픽 JSON 필드, `event-id` header, 같은 키의 같은 파티션
  - 토픽 계약 변경 시: 이 테스트 실패

## 대안과 버린 이유

- 비교 축 1: 비용(이 PR 신규 작성 줄 수, 이후 유지 부담)
- 비교 축 2: 위험(범위 확대, 거짓 안심)

| 대안 | 비용 | 위험 | 판단 |
| --- | --- | --- | --- |
| (a) consumer 없이 계약만 문서화, 6단계 행 범위 밖 표시 | 문서 몇 줄 | 중복 제거, 다중 인스턴스, 재시작, 중단이 가정으로 잔존. 문서와 토픽 형식 불일치 미탐지 | 근거 공백 미보완으로 버림 |
| (b) 테스트 전용 참조 consumer와 통합 테스트 | 테스트 클래스 2개, 컨테이너 PostgreSQL 1개와 Kafka 1개 | 참조 consumer는 실제 consumer 아님. 통과와 제품 consumer 정합은 별개 | 채택 |
| (c) 운영 consumer 모듈 | 새 모듈, 배포 단위, 설정, 알림, 소유자 | consumer 역할(원장, 가용성 projection, 감사)의 제품 요구 부재. 근거 없는 제품 범위 생성 | 버림 |

- (b) 컨테이너: `ReservationEventKafkaIntegrationTest`와 같은 PostgreSQL 1개, Kafka 1개
- (b)의 위치: 증거 공백을 닫는 가장 작은 방법
  - (a): 같은 공백 잔존
  - (c): 공백보다 훨씬 큰 범위 도입
- 참조 consumer 역할 1: consumer 구현자용 계약 구현
- 참조 consumer 역할 2: relay가 실제 쓰는 토픽에서 계약 성립 증거

## 결과와 한계

- 확인 항목과 조건: [EXP-082](../../03-experiments/EXP-082-event-consumer-contract.md)
- 참조 consumer의 적용 효과: PostgreSQL 행
  - 실제 consumer 부수 효과(다른 DB, HTTP 호출): 단일 트랜잭션 묶음 불가
  - 해당 경우 멱등성: 효과 쪽 키로 별도 보장
  - 이 테스트의 증명 범위: 해당 경우 미증명
- 같은 workflow 이벤트 순서 뒤집힘([ADR-0067](ADR-0067-event-log-kafka-relay.md) 한계) 유발 입력: 미생성
- 참조 consumer: 버전 순서 재정렬 미수행, 중복 제거만
- 규모: 파티션 2개, consumer 2개, 이벤트 18~36건
- 규모 확장 거동: `설계상 제외`(파티션 2개·이벤트 18~36건)

## 검증 상태

- 참조 consumer 계약: `측정`(EXP-082, 파티션 2, consumer 2, 이벤트 18~36건)
- 중복 제거: `측정`(참조 consumer 적용)
- 버전 순서 재정렬: `설계상 제외`(중복 제거만)
- 실제 consumer 부수 효과(다른 DB / HTTP): `설계상 제외`(단일 트랜잭션 불가)
- 규모 확장: `설계상 제외`
- 운영 consumer 도입: `운영 게이트`(consumer 서비스 또는 외부 토픽 구독 조건)

## 실패 경로와 되돌리기

- CI 불안정 시: 테스트 클래스 삭제
- 운영 코드, 스키마, 설정: 변경 0건, 되돌릴 대상 부재
- 향후 운영 consumer 도입 시: 참조 consumer와 테스트를 계약 테스트로 이관
  - 선행: 같은 불변식 통과

## 후속

- 범위 밖: 파티션 다수와 relay 보유 application kill 시나리오([EXP-068](../../03-experiments/EXP-068-stage-evidence-map.md) 후속 4번)
- 운영 consumer 필요 조건: consumer 서비스 생성 또는 외부 시스템의 토픽 구독
  - 해당 조건 확인 시: 별도 ADR

## 정정

- 정정: 구 `KafkaIntegrationTest`는 현재 `ReservationEventKafkaIntegrationTest`
