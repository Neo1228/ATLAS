# EXP-151: hot-sku 2,000/s 5초 polling gate와 status pool

- 상태: ✓ clean 1회, 2,000/s 목표 달성
- 날짜: 2026-12-05
- 관련: [#963](https://github.com/Neo1228/ATLAS/issues/963), [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md), [EXP-150](EXP-150-hot-sku-polling-k6-memory.md), [EXP-149](EXP-149-status-polling-and-observability-overhead.md)

## 목적

- terminal webhook, batch status, 전용 status read pool, finalizer lease, claim/compensation 분리 후 5초 polling hot-sku 2,000/s를 재측정한다
- 실제 Grafana 화면으로 완료율, p95, CPU, gate 결과를 남긴다

## 조건

- commit: `cc187a88` (`main`)
- 2,000/s, 60초, `POLL=1`, `POLL_INTERVAL_MS=5000`, `MAX_VUS=6000`, `K6_MEM_LIMIT=6g`, k6 2 generators
- 앱 1대, 3 CPU, Hikari 10, stock 1,000, Redis gate, app 1 replica
- 공식 수치는 `JFR=0`; `JFR=1` 교차 측정을 별도로 1회 실행
- Grafana sidecar가 같은 Docker network에서 앱 `/actuator/prometheus`를 2초마다 scrape
- 측정 전 남은 hot-sku stack 3개를 제거하고 `atlas-prodlike`를 일시 정지; 시작 시 host load1 3.68
- 스크린샷은 Grafana image renderer가 만든 실제 대시보드 PNG이며 합성 이미지가 아니다

## 결과

| 실행 | iterations | 완료/s | dropped | vus max | 202 | 409 | 503 | p50/p95/p99 ms | app CPU avg/max % | PG CPU max % | Hikari pending max | invariant |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | --- |
| 공식 (`JFR=0`) | 118,838 | 1,976.4 | 1,165 | 1,050 | 1,000 | 117,838 | 0 | 0.4 / 4.6 / 32.2 | 85 / 171 | 47 | 0 | true |
| 교차 (`JFR=1`) | 118,353 | 1,967.9 | 1,650 | 1,077 | 1,000 | 117,353 | 0 | 0.4 / 6.4 / 81.3 | 127 / 289 | 92 | 0 | true |

- 두 실행 모두 admitted 1,000, `RESERVED` 1,000, nonterminal 0, 재고 초과 판매 0
- 공식 실행은 `fail_closed` 0, `fail_open` 0, `503` 0
- 공식 실행 dropped 1,165건은 offered 120,000건의 0.97%
- 앱 CPU 최대 171%는 3 CPU 한도 300%의 57%다. 표의 CPU는 Docker 기준 퍼센트다
- Hikari pending 최대 0, PostgreSQL CPU 최대 47%, location 최대 41%

## 제외한 오염 실행

같은 날 첫 두 실행은 측정 대상 외 부하가 남아 있어 수치로 쓰지 않는다.

| 실행 | 완료/s | dropped | 503 | 제외 이유 |
| --- | ---: | ---: | ---: | --- |
| 오염 1 | 834.3 | 65,999 | 24,037 | hot-sku stack 3개와 `atlas-prodlike-kafka` CPU 81%가 동시에 실행, Redis 200ms command timeout |
| 오염 2 | 221.9 | 81,073 | 14,622 | 위 stack이 남은 상태에서 JFR 실행 |

- 오염 실행의 503은 gate command timeout 뒤 fail-closed가 만든 값이다
- 스택을 모두 제거하고 `atlas-prodlike`를 일시 정지한 뒤 공식 실행을 다시 했다
- `atlas-prodlike`는 측정 후 원상 복구했다

## GUI 캡처

![clean 2,000/s 5초 polling](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-0000/exp151-clean-2k.png)

- RPS는 2,000/s plateau, 대부분 409, 202는 1,000건만 발생
- gate outcome은 rejected 우세, fail_closed와 fail_open은 0
- 앱 CPU는 3-core 한도의 약 57%까지 상승, Hikari max 10에 pending 0

![환경 오염으로 제외한 실행](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-0000/exp151-contended-invalid.png)

- 제외 실행의 화면이다. `fail_closed`와 503이 함께 나타나며, 공식 결과와 같은 조건이 아니다

## 주장과 증거

| 주장 | 증거 | 확신도 |
| --- | --- | --- |
| 2,000/s, 60초, 5초 polling 조건에서 완료율 1,976.4/s | `report.json`, `summary-g0/g1.json`, GUI RPS 패널 | 높음 |
| Redis gate fail-closed와 503이 0 | `report.json`의 status·gate 집계, GUI gate 패널 | 높음 |
| admitted 1,000 workflow가 모두 `RESERVED`이고 재고 invariant 유지 | `invariant.json`, `workflow-states.txt` | 높음 |
| 이전 EXP-150의 1,298/s, p95 461ms보다 개선 | 두 EXP의 표와 GUI | 중간: 같은 commit의 A/B가 아니고 호스트 상태가 다름 |
| status read pool과 webhook 계약의 기여를 분리 | 변경 전후 동일 호스트 A/B 없음 | 낮음: 다음 실험에서 분리 필요 |

## 해석

- 공식 실행은 2,000/s offered에서 dropped 0.97%로 사실상 목표를 채웠다
- 완료 요청 대부분은 Redis gate의 409이며, 실제 주문 workflow는 1,000건만 통과했다. 따라서 이 수치는 2,000/s 주문 쓰기 처리량이 아니라 admission gate 경로 처리량이다
- 3 CPU에서 앱 CPU max 171%, PostgreSQL max 47%, Hikari pending 0이므로 이 조건의 병목은 DB pool이나 앱 CPU 포화가 아니었다
- EXP-150의 1,298/s, p95 461ms와 비교하면 개선됐지만, 회차와 호스트 부하가 달라 코드 변경만의 효과로 단정하지 않는다

## 한계

- clean 조건 1회 측정이며, 같은 commit에서 반복하지 않았다
- 같은 호스트에서 k6, PostgreSQL, 앱을 공유했고, 측정 중 `catxi`와 k3d 등 무관한 컨테이너가 남아 있었다
- k6 `vus max`는 1,050으로 `MAX_VUS=6000`에 도달하지 않았다. k6 client 포화는 관측되지 않았다
- 5초 polling은 admitted 1,000건에 대해서만 발생했다. webhook callback 경로와 batch status 경로는 이번 부하에 포함하지 않았다
- GUI 캡처는 로컬 sidecar 대시보드에서 만들었고, 대시보드 JSON은 저장소에 커밋하지 않았다. 수치의 정본은 위 표다

## 재현

```sh
git switch --detach cc187a88
OUT="$(mktemp -d)"
KEEP_STACK=1 POLL=1 POLL_INTERVAL_MS=5000 MAX_VUS=6000 K6_MEM_LIMIT=6g \
  K6_CPUS=2 APP_CPUS=3 APP_REPLICAS=1 GENERATORS=2 GATE=redis \
  RATES=2000 DURATION=60s STOCK=1000 OUT="$OUT" \
  bash load-tests/run-hot-sku-coordinator.sh
```

- 결과 덤프와 JFR은 저장소에 커밋하지 않고 `$OUT`에 남긴다
- `JFR=1`을 추가하면 앱 JVM 비행 기록을 `$OUT/hot.jfr`로 수집한다
- Grafana sidecar는 실행 디렉터리 밖에서 앱 컨테이너 IP를 scrape하도록 구성했고, 공식 캡처는 그 화면에서 만들었다

## 다음

1. `X-Reservation-Callback-Url`을 설정한 webhook 경로와 batch status 경로를 같은 2,000/s 조건에서 분리 측정한다
2. 4 CPU 또는 앱 2대에서 headroom과 gate/DB 병목을 비교한다
3. 반복 2회 이상으로 1,976/s와 p95 4.6ms의 분산을 확인한다
