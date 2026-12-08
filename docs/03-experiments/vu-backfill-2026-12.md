# 2026-12 VU backfill

- 목적: rate는 있으나 VU가 없던 문서의 실제 VU/preAllocated/max/generator/threads를 원문에서 복원
- 정본: [traffic-scenario-inventory.md](traffic-scenario-inventory.md)
- 원칙: 스크립트 기본값과 본문 명령을 우선; 발견하지 못한 값은 `미기록`으로 기록

## 복원 결과

| 문서 | rate | VU | 근거 |
|---|---:|---|---|
| [EXP-051](EXP-051-login-herd-connection-nesting.md) | 25~300 req/s | preAllocated 100 / max 3,000 | `login-herd.js` 기본값 |
| [EXP-053](EXP-053-inventory-location-failure-load.md) | 1,000/s | 100 last-unit / max 1,000 | 본문 조건 |
| [EXP-061](EXP-061-event-log-fanout-and-replay.md) | 500~10,000/s | writer 4 connections, consumer 3~12 | 본문 환경 |
| [EXP-089](EXP-089-kafka-outage-repeated.md) | 20 wf/s | producer 1, consumer group 1 | harness 실행 단위 |
| [EXP-091](EXP-091-kafka-first-delivery-order.md) | 20 wf/s | producer 1, consumer group 1 | harness 실행 단위 |
| [EXP-100](EXP-100-kafka-first-delivery-fix-real-stack.md) | 20 wf/s | producer 1, consumer group 1 | harness 실행 단위 |
| [EXP-106](EXP-106-scheduler-hikari-pool-starvation.md) | 20/60/200 req/s | VUS 300 / maxVUS 800 | inline k6 기본값 |
| [EXP-110](EXP-110-recovery-worker-pool-clean-rerun.md) | 60/200 req/s | VUS 300 / maxVUS 800 | inline k6 기본값 |
| [EXP-135](EXP-135-product-search-http-mixed-load.md) | 25 rps + 25 writes/s | SEARCH_VUS 8 / max 24 | `catalog-search/mix.js` |
| [EXP-139](EXP-139-flash-sale-catalog-read-path.md) | 1,000 rps | VUS 1,000 | 재현 명령 |
| [EXP-147](EXP-147-outbox-bloat-retention-60m.md) | 1,000 writes/s | psql writer 1 session | 본문 쓰기 배분 |
| [EXP-148](EXP-148-hot-sku-cpu-profile.md) | 2,000 req/s | 40 threads | 본문 client 조건 |
| [EXP-150](EXP-150-hot-sku-polling-k6-memory.md) | 2,000 req/s | MAX_VUS 6,000 | 본문 조건 |
| [EXP-153](EXP-153-webhook-delivery-and-batch-2-instance.md) | 2,000~2,600/s | preAllocatedVUs 600 | 본문 조건 |
| [EXP-155](EXP-155-kafka-pause20-before-after.md) | 20 wf/s | producer 1 | harness 실행 단위 |

## VU가 아닌 단위

| 문서 | 단위 | 의미 |
|---|---|---|
| EXP-061 | DB connection 4, consumer group 3~12 | writer/consumer 동시성 |
| EXP-089/091/100 | producer 1, consumer group 1 | Kafka client |
| EXP-147 | psql session 1 | synthetic writer |
| EXP-155 | producer 1 | Kafka client |

- `producer 1`은 k6 VU가 미해당; Kafka client process 수
- `consumer group 1`은 consumer instance 1개를 뜻하지 0건; group과 instance를 분리
- `threads 40`은 VU와 같은 값이 미해당; harness client thread 수
- `preAllocated 100`은 max 3,000과 함께 사용; pre만 적으면 tail VU를 은폐

## 남은 VU 미기록

- inventory의 VU `-` 94개는 기능/장애/CI/모델 평가가 대부분
- rate가 있는데 VU가 없는 문서는 [traffic-scenario-inventory.md](traffic-scenario-inventory.md)의 `rate는 있으나 VU가 없는 문서` 절을 기준
- 다음 재측정은 VU를 먼저 고정하고 rate를 정렬; VU 없이 rate만 올리면 `dropped_iterations`가 capacity로 오인

## 검증

```sh
python3 load-tests/traffic-inventory_check.py
```

- 156 files / 156 rows
- 각 EXP 상단 inventory 링크
- JSONL 필수 키
- VU backfill 값은 JSONL과 표에 반영
