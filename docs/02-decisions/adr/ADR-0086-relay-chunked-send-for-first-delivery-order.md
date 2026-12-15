# ADR-0086: relay 덩어리 분할 전송과 첫 전달 순서

- 상태: Accepted(구현 완료, 로컬 측정)
- 날짜: 2026-11-25
- 관련 결정: [ADR-0067](ADR-0067-event-log-kafka-relay.md), [ADR-0082](ADR-0082-relay-batch-size-and-producer-log.md), [ADR-0087](ADR-0087-consumer-contract-first-delivery-order-and-rebalance.md)
- 근거: [EXP-091](../../03-experiments/EXP-091-kafka-first-delivery-order.md), [EXP-089](../../03-experiments/EXP-089-kafka-outage-repeated.md), 이슈 [#644](https://github.com/Neo1228/ATLAS/issues/644)

## 문제

- 증상: broker 20초 정지 후 복구 시 같은 workflow의 높은 `aggregateVersion`이 낮은 버전보다 먼저 첫 전달([#644](https://github.com/Neo1228/ATLAS/issues/644))
- 빈도: 재현기, 운영 클래스 기준 144 시행-단계 중 11(7.6%), 누락 0
- 원인
  - 한 파티션에 producer batch 다중 잔류 상태의 broker 정지
  - batch마다 전송 시한의 개별 진행 → 앞 batch 만료, 뒤 batch 생존 후 선기록
  - producer의 epoch 증가와 sequence 재부여
  - relay의 실패 묶음 처음부터 재전송 → 낮은 버전이 높은 버전 뒤로 밀림
- 무효 대책: `max.in.flight=1`, producer 교체, replica 1대

## 결정

1. `KafkaReservationEventPublisher.publish`: 묶음을 64KB(추정 크기) 이하 덩어리로 분할, 덩어리마다 `flush`와 전체 ack(또는 실패) 대기 후 다음 덩어리 전송. 한 덩어리 실패 시 뒤 덩어리 미전송, 예외 → cursor 유지
2. producer 설정
   - `batch.size` = 덩어리의 2배(128KB), `linger.ms` 1000
   - 덩어리는 `flush`로 즉시 전송 → linger 대기 0
   - 덩어리 1개 = 파티션마다 producer batch 1개
3. 전송 한도(`send-timeout`): 덩어리 1개 적용
   - 마지막 덩어리 완료까지 최악 `send-timeout`의 2배
   - `ReservationEventScheduler`: `lease-duration ≥ 2 × send-timeout + 5초` 검사
   - 기본 PT30S, PT10S 통과, 환경 변수 기본값 불변

## 근거

- [EXP-091](../../03-experiments/EXP-091-kafka-first-delivery-order.md): 운영 클래스, 같은 재현기와 부하, 교차 라운드 비교
  - 수정 전 11/144, 수정 후 0/144(95% 상한 2.1%, Fisher p=0.0008, 탐색)
  - 대안 실패: `max.in.flight=1` 3/108, producer 교체 10/108, replica 1대 14/108(원래 설정 14/216)
- 변이 시험: 덩어리 상한 제거, 덩어리 사이 ack 대기 제거 → `KafkaReservationEventPublisherTest` 실패

## 가정

- **가정 1: 처리량 영향 소폭**
  - 현재 부하(초당 40건)에서 relay 묶음은 대부분 한 덩어리
  - 처리량 한계 시험 미실시
- **가정 2: 64KB 덩어리의 batch 수용**
  - 이벤트 payload 수백 바이트, 추정 오버헤드 128바이트/레코드
  - 파티션 하나 집중 시에도 128KB batch 하나에 수용
  - payload 대형화 시 가정 파손 → 덩어리 크기 동시 검토
- **가정 3: 재현기 결과의 실스택 동일성**
  - 재현기: DB 없음, 메모리 이벤트 로그
  - 같은 publisher와 producer 설정 클래스 사용, 실제 스택 반복 미실시

## 한계

- 측정 조건: 단일 broker, 로컬 호스트, 공유 머신, pause 20초
- 미검토: 장기 중단, 다중 broker, `min.insync.replicas`
- 순서 약속 범위: "첫 전달" 한정, 실패 묶음 재전송은 낮은 버전을 높은 버전 뒤에 재적재(재전달)
  - 중복 제거와 정렬: consumer 책임([ADR-0087](ADR-0087-consumer-contract-first-delivery-order-and-rebalance.md))
- `가정`: batch 260,925개 중 순서 이탈 10개, 원인 미판별

## 검증 상태

- `측정`: EXP-091 수정 전 11/144, 수정 후 0/144(95% 상한 2.1%)
- `계산`: Fisher p=0.0008, 대안 실패 3/108, 10/108, 14/108
- `가정`: 처리량 영향 소폭(초당 40건), 64KB 덩어리 batch 수용, 재현기 결과 실스택 동일성
- `설계상 제외`: 장기 중단, 다중 broker, `min.insync.replicas`
- `가정`: batch 260,925개 중 순서 이탈 10개 원인 미판별

## 대안과 버린 이유

| 대안 | 버린 이유 |
| --- | --- |
| 아무것도 안 함 | 문서화한 순서 약속과 실제의 불일치 방치, relay 계약 정합 비용은 소규모 |
| `max.in.flight.requests.per.connection=1` | 위반 잔존(3/108), 처리량만 감소 |
| 실패 시 producer 교체 | 위반 잔존(10/108) |
| 묶음 100(ADR-0082) | 확률 하향만, 보장 아님, 36 시행-단계 0건이나 상한 8.3% |
| 트랜잭션 producer | batch 하나 보장을 더 작은 변경으로 획득, 시험 미실시 |

- 묶음 100 상세: 100건(약 11KB)은 batch 하나 수용이 다수, 그래도 상한 8.3%

## 실패 경로와 되돌리기

- 되돌리기: 이 PR revert(migration과 기능 플래그 없음)
- `lease-duration` 검사 동반 복귀, 운영 설정 변경 0건
- 검증: 재현기에서 `fix` 클래스를 `base`로 교체한 교차 라운드로 위반 재발 확인, git revert 배포 자체 미시험
- 탐지: 재현기 위반 감사(`load-tests/kafka-outage/RelayOrderRepro.java`), relay lag, failed counter
