# ADR-0082: relay 묶음 100, producer 로그 억제

- 상태: Accepted(구현 완료, 로컬 측정)
- 날짜: 2026-11-25
- 관련 결정: [ADR-0067](ADR-0067-event-log-kafka-relay.md), [ADR-0076](ADR-0076-reference-consumer-in-tests-only.md)
- 근거: [EXP-089](../../03-experiments/EXP-089-kafka-outage-repeated.md), [EXP-072](../../03-experiments/EXP-072-kafka-outage-relay.md), [EXP-078](../../03-experiments/EXP-078-relay-lease-length.md)

## 문제

- relay 동작: broker 응답 정지(`pause`) 시 한 묶음 기록 후 실패 처리, 같은 묶음 재전송
- 중복 크기: 묶음 크기에 비례
- 기본 묶음 500건, `pause` 20초·45초 중단 시 실행당 평균 중복 181건, 202건
- Spring Kafka 기본 `LoggingProducerListener`: 전송 실패 레코드마다 payload 포함 ERROR 기록
  - `ReservationEventScheduler`의 실패 로그 1분 1회 제한 설계 우회
- 45초 중단 시 앱 로그 중앙 1,801줄, 레코드별 ERROR 426줄
- 질문: 두 소음원의 축소 방법

## 결정

1. `event-relay.batch-size` 기본값 500 → 100(`application.yml`, `ReservationEventScheduler`의 `@Value` 기본값, 운영 문서). 환경 변수 `ATLAS_ORDER_INVENTORY_RESERVATION_EVENT_RELAY_BATCH_SIZE`로 즉시 되돌리기, 스키마와 API 변경 0건
2. relay의 `KafkaTemplate`에 no-op `ProducerListener` 지정, 레코드별 실패 로그 제거. 실패 노출 수단: publisher 예외, `atlas.order.inventory.event.relay.failed` counter, throttle WARN
3. `send-timeout`(PT10S)과 `lease-duration`(PT30S) 유지

## 근거

[EXP-089](../../03-experiments/EXP-089-kafka-outage-repeated.md) 결과 3: 같은 하네스와 호스트, 조건마다 n=5, 호스트 부하 상이

- `pause20` 중복 평균 181 → 71.8(순열 검정 단측 p=0.048)
- `pause45` 중복 평균 202.4 → 104.4(p=0.024)
- batch 100에서 `pause`, `delay6s` 중복 최대 108~110, batch 크기에 근접
- 누락과 순서: 모든 설정에서 불변
- `pause45` 앱 로그 줄 수 중앙값: batch 500에서 1,801, batch 100에서 518, listener 제거 후 57
- 레코드별 ERROR 줄: 426 → 110, 최종 0
- 소진 시간(맥락용): 설정과 무관하게 0.5~2.7초

## 가정

- **가정 1: consumer의 중복 필터 전제**
  - `eventId`, `aggregateVersion` 기반 필터 → 중복 건수는 정확성이 아닌 부하와 소음의 문제(ADR-0067)
  - 전제 위배 시(중복 필터 불가 consumer) 중복 감소의 중요성 상승, 값 하향 근거 강화
- **가정 2: 처리량 여유**
  - 묶음 축소 시 DB 읽기와 lease 왕복 증가, 다만 relay 처리량은 초당 수천 건 미만
  - 처리량 한계는 `추가 검증`(EXP-089, 부하 초당 40건 조건)
- **가정 3: 장애 알림 경로**
  - 운영 Kafka 장애 알림 담당: counter와 WARN
  - 레코드별 payload ERROR 참조처 부재(저장소 검색 0건)

## 대안과 버린 이유

| 대안 | 판단 |
| --- | --- |
| batch 500 유지, 로그만 제거 | 중복 크기를 줄이는 가장 단순한 설정(값 하나)을 두고 측정 이득 포기 |
| batch를 더 작게(예: 20) | `가정`: batch 20 실행 없음, batch 100 측정값과 `delay6s` 중복 증가 경향으로 기각 |
| `send-timeout` 축소로 `pause` 중복 감소 | 시한 초과 묶음이 이미 기록된 뒤 실패해 중복 발생, 해당 조합은 `가정`이며 lease 제약(`send-timeout + 5초`)으로 유지 |
| producer `batch.size` 확대로 순서 역행(#644) 차단 | 시험했으나 위반 미소멸, rollback(EXP-089 결과 2) |
| `ReservationEventScheduler`에 실패 로그 억제 추가 | 기존 구현 존재, 문제는 producer 쪽 listener |

## 한계

- `delay6s`: batch 100에서 중복 중앙값 39 → 108(각 n=5), batch 100의 중복 감소는 모든 장애에 비적용
- 첫 전달 순서 역행([#644](https://github.com/Neo1228/ATLAS/issues/644)): 이 변경과 무관, 원인 미확정, 결정 범위 밖
- 측정 환경: 로컬 단일 호스트, 단일 broker, 공유 머신, 처리량 한계는 `추가 검증`(EXP-089)

## 실패 경로와 되돌리기

- 되돌리기: 환경 변수 `ATLAS_ORDER_INVENTORY_RESERVATION_EVENT_RELAY_BATCH_SIZE=500` 설정 또는 이 커밋 revert, 스키마와 API 변경 0건
- 전송 실패 식별 불가 환경(counter와 WARN 미수집): `ProducerListener` 지정 코드 삭제

## 검증 상태

- 중복 감소: `측정`, EXP-089 조건마다 n=5, pause20 평균 181 → 71.8
- 로그 감소: `측정`, pause45 중앙값 1,801 → 518, listener 제거 후 57줄
- 누락 / 순서 불변: `측정`, 모든 설정에서 동일
- batch 20 / send-timeout 축소: `가정`, 해당 조합 실행 0회
- 처리량 한계 / 다중 노드: `추가 검증`, EXP-089(부하 초당 40건)
