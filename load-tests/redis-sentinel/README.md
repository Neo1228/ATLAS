# Redis Sentinel e2e harness

기존 hot-SKU harness에 `GATE=redis-sentinel` arm을 추가한 실행 안내다. 앱은 Sentinel master를 `MasterReplica`로 연결하고, 이전 primary 정지 뒤 gate 결과를 측정한다.

## 실행

```sh
GATE=redis-sentinel \
REDIS_STOP_PRIMARY_AFTER=10 \
RATES=100 DURATION=60s STOCK=1000000 \
OBSERVABILITY=1 KEEP_STACK=1 \
OUT="$PWD/.local/redis-sentinel/closed" \
bash load-tests/run-hot-sku-coordinator.sh
```

- `GATE=redis-sentinel`: primary 1, replica 1, sentinel 3
- `REDIS_STOP_PRIMARY_AFTER`: 측정 창 시작 뒤 이전 primary 정지
- `OBSERVABILITY=1`: Prometheus `19090`, Grafana `13000`
- `KEEP_STACK=1`: 캡처 뒤 수동 정리

fail-open arm:

```sh
ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_FAIL_OPEN=true \
GATE=redis-sentinel REDIS_STOP_PRIMARY_AFTER=8 \
RATES=100 DURATION=30s STOCK=1000000 OBSERVABILITY=1 KEEP_STACK=1 \
OUT="$PWD/.local/redis-sentinel/open" \
bash load-tests/run-hot-sku-coordinator.sh
```

## 결과 위치

- `rate-<n>/before.txt`, `after.txt`: gate counter snapshot
- `rate-<n>/actuator.log`: 5초 gate counter 시계열
- `rate-<n>/app.log`: Sentinel 연결 생성, breaker, reconnect
- `rate-<n>/summary.json`: k6 status

## Grafana

- dashboard `atlas-redis-sentinel`
- panel: gate outcomes, fail-open reasons, HTTP status rate
- Prometheus target `app:8081/actuator/prometheus`

## 주의

- 측정 범위: 로컬 단일 호스트, app 1대
- 제외: 다중 app, AZ, network partition
- fail-open: gate만 통과, location 조건부 UPDATE가 초과 예약을 막는 기존 계약 유지
- `REDIS_STOP_PRIMARY_AFTER`: 이전 primary 실제 정지
- 단순 `sentinel failover`: 앱 연결 즉시 교체 보장 0건
