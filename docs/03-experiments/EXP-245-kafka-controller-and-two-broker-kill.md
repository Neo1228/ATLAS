# EXP-245: controller와 2 broker kill -9

## 질문

- KRaft 활성 controller broker를 `kill -9`한 뒤 20초 뒤 start하면 환불이 중복 없이 수렴하는가
- broker 2대를 동시에 `kill -9`한 뒤 20초 뒤 start하면 KRaft와 ISR이 복구되고 환불이 수렴하는가

## 변경

- 운영 코드와 하네스 변경 0건. [EXP-244](EXP-244-kafka-kill-and-million-rows.md)에 추가한 `KAFKA_KILL=1`과 기존 `KAFKA_STOP_CONTROLLER`, `KAFKA_STOP_COUNT` 조합으로 실행
- 두 run 모두 `PHASES=kafka KAFKA=1 KAFKA_BROKERS=3 KAFKA_ORDERS=6 KAFKA_REFUNDS=4 KAFKA_PAUSE_SECONDS=20 KAFKA_KILL=1 CONCURRENCY=2`

## 결과

| run | 정지 대상 | 시작 load1 | 최대 load1 | 검증 | 장애 환불 수렴 |
|---|---|---|---|---|---|
| `20261219-142633` | 활성 controller node 1 1대 | 5.41 | 14.94 | 15/15 | kill 뒤 25,576 ms, 재기동 4,429 ms와 4,506 ms 뒤 |
| `20261219-142935` | non-controller kafka2와 kafka3 2대 | 7.24 | 7.11 | 15/15 | kill 뒤 37,510 ms, 재기동 16,482 ms와 16,632 ms 뒤 |

- controller kill run:
  - `fault:broker-killed`에서 `controllerStopped=true`, `activeControllerNode=1`, 20,460 ms 뒤 start, ISR 복귀 4,294 ms
  - 주문 6건 `PAID`, capture 중복 0, 장애 wave 환불 2건 API 200과 재시도 0
  - outbox 8행 `DONE`, DLQ 0, lag 0, shadow finding 0
  - payment topic event-id 중복 1건: 같은 eventId record 2개, distinct 4와 record 5. consumer inbox가 중복을 흡수해 Sandbox와 DB 환불 중복 0
- broker 2대 kill run:
  - `stopCount=2`, 활성 controller node 1은 생존, 20,565 ms 뒤 start, ISR 복귀 1,587 ms
  - 주문과 환불 수렴, outbox 8행 `DONE`, DLQ 0, lag 0, topic event-id 중복 0, shadow finding 0
  - 장애 wave 환불 2건 API 200과 재시도 0

## 한계

- controller kill run은 최대 load1 14.94로 실행 중 clean window 기준 8 초과, 시간 값은 맥락용. 시작 load1 5.41은 기준 이내
- broker 2대 kill은 시나리오별 1회, 정지 시간 20초 1조건
- broker 3대 모두 정지와 디스크 정지는 실행 0건, broker 1대 네트워크 격리는 [EXP-246](EXP-246-kafka-network-isolation.md)에서 관찰
- controller kill run의 payment topic event-id 중복 record 1건은 inbox 흡수 확인만 했고, relay가 같은 eventId를 다시 발행한 경로 분리는 실행 0건
