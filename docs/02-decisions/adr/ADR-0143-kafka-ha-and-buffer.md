# ADR-0143: Kafka HA와 72시간 event 버퍼

- 상태: 채택, 로컬 HA 구성
- 날짜: 2026-12-08
- 관련:
  - [ADR-0053](ADR-0053-shared-infra-adoption-gates.md)
  - [#1130](https://github.com/Neo1228/ATLAS/issues/1130)
  - [EXP-161](../03-experiments/EXP-161-kafka-ha-broker-failure.md)

## 맥락

- event relay: 주문·재고 event의 Kafka 전송
- 기존 로컬 구성: broker 1대
- broker 정지: producer 실패, 장시간 이관·장애 중 event 보관처 0
- 결정 대상: 성능이 아니라 SPOF와 버퍼

## 결정

- 로컬 HA 기준: KRaft broker 3대, topic replication factor 3, min.insync.replicas 2, producer acks=all
- topic atlas.order-inventory.events: partitions 6, retention 72시간
- broker 1대 손실: 쓰기·읽기 유지
- broker 2대 동시 손실: min ISR 2 위반, 쓰기 거부
- Kafka UI: 로컬 증거 도구
- application 코드, topic 이름, relay cursor: 변경 0건

## 대안

| 대안 | 판정 |
|---|---|
| broker 1대 유지 | SPOF, 장애 중 producer 실패, 버퍼 0 |
| broker 2대 replication 2 | 1대 손실 시 min ISR 1, 손실 위험 |
| managed Kafka 3 AZ | 운영 권장, 로컬 재현·비용 제약 |
| Redis queue | 내구성, replay, partition 계약 0, Kafka 대체 불가 |
| PostgreSQL outbox 유지 | 원본 outbox 유지, downstream event 재생·버퍼 부족 |
| consumer/ingress buffer 추가 | 현재 소비자 계약 0, 필요 시 별도 ADR |

## 결과

- broker 1대 정지: partition ISR 2, producer acks=all 성공, URP 6
- broker 재시작: ISR 3 복구
- 대규모 이관: event 보관 상한 72시간, 그 이상 지연은 별도 용량·retention 결정
- 로컬 단일 호스트: rack·AZ 장애 재현 불가, 운영 배포는 3 AZ managed Kafka 전제
- Redis admission gate: 이 결정과 별개, 단일 노드 SPOF는 fail-open/closed 정책으로 제한

## 검증

- [EXP-161](../03-experiments/EXP-161-kafka-ha-broker-failure.md): broker 2 정지, producer acks=all, ISR 12/18, 복구 18/18
- `infra/kafka-ha/compose.yaml`와 README 재현 명령
- Kafka UI capture: broker failure 2 online, URP 6, ISR 12/18

## 외부 기준

- Apache Kafka, [Replication](https://kafka.apache.org/documentation/#replication): replica, ISR, min.insync.replicas
- Apache Kafka, [KRaft](https://kafka.apache.org/documentation/#kraft): controller quorum
- Confluent, [Kafka replication](https://docs.confluent.io/kafka/design/replication.html): acks와 min ISR trade-off
