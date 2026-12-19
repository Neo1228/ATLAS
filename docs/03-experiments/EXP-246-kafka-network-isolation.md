# EXP-246: Kafka broker 네트워크 격리 20초

## 질문

- Kafka 3 broker KRaft에서 broker 하나를 20초 동안 네트워크에서 격리한 뒤 다시 연결하면 환불이 중복 없이 수렴하는가

## 변경

- `load-tests/paypal-real-load/load-flow.mjs`에 `KAFKA_NETWORK_ISOLATE=1` 추가: 정지 집합 컨테이너의 네트워크를 `docker inspect`로 조회해 `docker network disconnect`로 격리하고 `KAFKA_PAUSE_SECONDS` 뒤 `docker network connect`로 복구
- fault 이벤트 이름 `fault:broker-isolated`와 `fault:broker-reconnected`, `brokerFault` 값 `isolate`
- `run-local.sh`에 `KAFKA_NETWORK_ISOLATE=1`은 `KAFKA_BROKERS=3`에서만 허용하고 `KAFKA_KILL=1`과 함께 쓸 수 없다는 검사 추가 및 사용 주석

## 결과

- 실제 PayPal Sandbox `kafka` phase, 결과 디렉터리 `.local/out/exp233/20261219-150437`, `PHASES=kafka KAFKA=1 KAFKA_BROKERS=3 KAFKA_ORDERS=6 KAFKA_REFUNDS=4 KAFKA_PAUSE_SECONDS=20 KAFKA_STOP_COUNT=1 KAFKA_NETWORK_ISOLATE=1 CONCURRENCY=2`:
  - 활성 controller node 3은 생존, non-controller broker 1대 격리
  - `fault:broker-isolated` 뒤 20,212 ms 만에 reconnect, ISR 복귀 10,979 ms
  - 주문 6건 `PAID`, capture 중복 0
  - 장애 wave 환불 2건: API 200, 재시도 0, reconnect 뒤 11,116 ms와 11,195 ms(요청부터 31,932 ms)에 `COMPLETED/DONE`
  - refund outbox 4행과 result outbox 4행 `DONE`, `attempts` 최대 1과 2 이상 행 0
  - DLQ 0, lag 0, topic event-id 중복 0, shadow finding 0
  - 검증 15/15 통과
  - 시작 load1 7.07, 최대 8.25

## 한계

- broker 1대 격리, 20초 1회, 격리 실패 run 0건
- controller broker 격리와 2대 동시 격리, 파티션 손실이 장기간 이어진 경우, broker 3대 격리는 실행 0건
- 최대 load1 8.25로 실행 중 clean window 기준 8을 조금 넘음, 시간 값은 맥락용
- 네트워크 격리는 docker network disconnect 한 방식만, iptables 또는 tc 지연 주입은 실행 0건
