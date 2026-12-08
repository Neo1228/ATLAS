# Capacity model CLI

- 파일: `load-tests/capacity-model.py`
- 목적: offered, p95, hit ratio, DB hold time을 받아 Little's law와 pool/Redis/Kafka 부하를 계산
- 측정기가 미해당; 입력하지 않은 값은 `null`이고 추정0건
- 기준: [ADR-0160](../docs/02-decisions/adr/ADR-0160-capacity-model-and-saga-boundaries.md), [EXP-162](../docs/03-experiments/EXP-162-capacity-model-validation.md)

## 입력

| 인자 | 의미 | 필수 |
|---|---|---|
| `--offered` | offered request rate | 예 |
| `--p95-ms` | p95 service time | 예 |
| `--hit-ratio` | cache hit ratio 0..1 | 아니오 |
| `--db-latency-ms` | DB connection hold time | 아니오 |
| `--db-pool-max` | 설정된 Hikari maximumPoolSize | 아니오 |
| `--redis-ops-hit` | hit 1건의 Redis ops | 아니오, 기본 2 |
| `--redis-ops-miss` | miss 1건의 Redis ops | 아니오, 기본 4 |
| `--safety-factor` | pool/instance 여유율 | 아니오, 기본 1.3 |
| `--measured-rps-per-instance` | instance당 측정 처리량 | 아니오 |
| `--event-fanout` | event 종류별 consumer 배수 | 아니오 |
| `--event-bytes` | event 평균 byte | 아니오 |
| `--target-bytes-per-partition` | partition 목표 byte/s | 아니오 |

## 출력

| 필드 | 산식 |
|---|---|
| `little_concurrency` | `offered × p95_s` |
| `miss_rps` | `offered × (1 - hit_ratio)` |
| `db_qps` | `offered × (1 - hit_ratio)` |
| `required_pool` | `ceil(db_qps × db_latency_s × safety)` |
| `redis_ops_per_s` | `offered × (1 + hit_ops × h + miss_ops × (1 - h))` |
| `required_instances` | `ceil(offered / measured_rps_per_instance × safety)` |
| `kafka_events_per_s` | `offered × event_fanout` |
| `kafka_bytes_per_s` | `events_per_s × event_bytes` |
| `required_partitions` | `ceil(bytes_per_s / target_bytes_per_partition)` |

- `required_pool`은 설정된 pool이 작으면 exit code 2와 `warning`을 낸
- `db_latency_ms`는 HTTP p95가 아니라 DB connection hold time
- `p95_ms`는 같은 arm의 값; cache off p95를 cache on pool 계산에 쓰지 0건

## 예

```sh
python3 load-tests/capacity-model.py \
  --offered 30 --p95-ms 11013.9 --hit-ratio 0.841
```

```json
{
  "offered_rps": 30.0,
  "p95_s": 11.0139,
  "hit_ratio": 0.841,
  "little_concurrency": 330.401,
  "miss_rps": 4.77,
  "db_qps": 4.77,
  "required_pool": null,
  "redis_ops_per_s": 97.55,
  "required_instances": null,
  "kafka_events_per_s": null,
  "kafka_bytes_per_s": null,
  "required_partitions": null
}
```

- 위 출력은 `db_latency_ms`를 넣지 않아 `required_pool`이 null
- pool까지 계산하려면 DB hold time을 별도로 측정해 넣는

## 테스트

```sh
python3 load-tests/capacity-model_test.py
```

- Little's law, cache miss QPS, pool ceiling, Redis ops, instance 수, Kafka partition, null 유지 회귀를 검증
- 외부 의존성 0건, 네트워크 호출 0건

## 한계

- p95 하나로 tail 전체를 설명0건
- DB hold time과 HTTP p95를 섞으면 pool이 과대해진
- Kafka partition 목표 byte/s는 broker disk와 compression에 따라 달라진
- 산식은 capacity 후보를 줄이는 도구가 아니라 입력 누락을 드러내는 도구

- 출력 단위는 JSON 숫자이며, 표시용 반올림과 원 계산을 구분
