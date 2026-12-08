# EXP-161: Kafka HA broker 1대 장애

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `1 producer event`, S/P `S0/P0`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 상태: 측정 완료, 애플리케이션 부하 제외
- 날짜: 2026-12-08
- 관련: [ADR-0143](../02-decisions/adr/ADR-0143-kafka-ha-and-buffer.md), [#1130](https://github.com/Neo1228/ATLAS/issues/1130)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 |
| rate | - |
| VU/thread | 1 producer event |
| duration | - |
| dataset | Kafka 3 broker; RF 3 |
| 공식 | 공식 미적용 (rate 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | app load 0 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- KRaft 3 broker, replication factor 3, min ISR 2에서 broker 1대 정지 시 producer acks=all 성공 여부
- broker 복구 후 ISR 3 복귀 여부

## 조건

- `infra/kafka-ha/compose.yaml`
- broker 3대, 단일 호스트, Docker Desktop/Colima
- topic `atlas.order-inventory.events`: partitions 6, replication 3, min ISR 2, retention 72시간
- 장애: `docker stop atlas-kafka-2`
- producer: `kafka-console-producer.sh --producer-property acks=all`, 1건
- 앱·부하 client 연결: 0건
- Kafka UI v0.7.2

## 결과

### broker 2 정지

Kafka UI:

![Kafka UI broker 2 정지](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1130/kafka-ha-failure2.png)

- Broker Count 2
- URP 6, In Sync Replicas 12/18, Out Of Sync Replicas 6
- partition별 ISR 2, 예: `Isr: 3,1`, `Isr: 1,3`

producer:

```text
echo 'ha-failure-probe' | docker exec -i atlas-kafka-1 \
  /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server kafka-1:9092 \
  --topic atlas.order-inventory.events \
  --producer-property acks=all
```

- 출력 오류 0건, partition 1 offset 1(정지 중 1건 기록)
- acks=all과 min ISR 2 조건에서 leader와 replica 1대 ack

### broker 2 복구

Kafka UI:

![Kafka UI broker 3대 복구](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1130/kafka-ha-healthy.png)

- Broker Count 3
- ISR 18/18, URP 0
- partition별 `Isr: 3,1,2` 등 3 replica

## 해석

- broker 1대 손실: 쓰기 지속, under-replicated partition 6
- broker 2대 손실: min ISR 2 위반, producer 실패가 정상
- 이 실험 범위: broker 1대 손실만 검증
- 72시간 retention: event 보관 상한, 그 이상 relay 지연은 별도 용량 결정

## 한계

- 단일 호스트 3 컨테이너: rack, AZ, 호스트 장애 아님
- 애플리케이션·k6 미연결: event relay e2e 처리량, 지연, 중복 미측정
- consumer, replay, ingress buffer: 추가 0건
- broker 2대 동시 장애, disk full, controller quorum 손실: 미측정
- Kafka UI broker count: active controller와 별개

## 재현

```sh
docker compose -p atlas-kafka-ha -f infra/kafka-ha/compose.yaml up -d
docker stop atlas-kafka-2
echo 'ha-failure-probe' | docker exec -i atlas-kafka-1 \
  /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server kafka-1:9092 \
  --topic atlas.order-inventory.events \
  --producer-property acks=all
docker exec atlas-kafka-1 /opt/kafka/bin/kafka-topics.sh \
  --bootstrap-server kafka-1:9092 \
  --describe --topic atlas.order-inventory.events
docker start atlas-kafka-2
```

## 결론

- broker 1대 정지 중 acks=all producer 성공
- ISR 12/18, 복구 후 18/18
- 앱 e2e: 후속 측정
