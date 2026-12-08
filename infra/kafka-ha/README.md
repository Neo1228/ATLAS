# Kafka HA와 버퍼 구성

event relay의 단일 broker SPOF 제거와 대규모 이관·장애 중 event 보관을 위한 최소 클러스터다. 애플리케이션 코드 변경은 0건이다.

## 구성

- KRaft combined mode 3 broker, `KAFKA_NODE_ID` 1~3
- topic `atlas.order-inventory.events`
  - partitions 6
  - replication factor 3
  - `min.insync.replicas=2`
  - `retention.ms=259200000`(72시간)
- producer `acks=all` 전제
- 손실 허용 범위: min ISR 2와 함께 결정
- Kafka UI `http://127.0.0.1:18090`

## 실행

```sh
docker compose -p atlas-kafka-ha -f infra/kafka-ha/compose.yaml up -d
open http://127.0.0.1:18090
```

topic 확인:

```sh
docker exec atlas-kafka-1 /opt/kafka/bin/kafka-topics.sh \
  --bootstrap-server kafka-1:9092 \
  --describe --topic atlas.order-inventory.events
```

## broker 1대 장애

- broker 2 정지 중 producer `acks=all` 성공
- partition별 ISR 2, 전체 ISR 12/18
- broker 2 재시작 후 ISR 18/18

```sh
docker stop atlas-kafka-2
echo 'ha-failure-probe' | docker exec -i atlas-kafka-1 \
  /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server kafka-1:9092 \
  --topic atlas.order-inventory.events \
  --producer-property acks=all
docker start atlas-kafka-2
```

## 애플리케이션 연결

`event-relay.bootstrap-servers`에 3 broker 목록을 둔다.

```yaml
atlas:
  event-relay:
    bootstrap-servers: kafka-1:9092,kafka-2:9092,kafka-3:9092
```

- 로컬 Compose host port: `127.0.0.1:19092`, `19093`, `19094`
- 컨테이너 내부 주소: `kafka-1:9092` 등

## 한계

- 로컬 단일 호스트 3 컨테이너: 호스트·랙 장애 격리 불가
- 운영 환경: 3 AZ managed Kafka 또는 별도 호스트 요구
- consumer, ingress buffer, replay 도구: 추가 0건, 기존 event relay는 outbox cursor 기반 유지
- replication 3: broker 1대 손실까지 허용
- broker 2대 동시 손실: 쓰기 거부
- 애플리케이션 부하와 end-to-end 지연: [EXP-161](../../docs/03-experiments/EXP-161-kafka-ha-broker-failure.md) 범위 밖
