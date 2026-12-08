# EXP-158: Prioritized load shedding

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `critical 4 VU; low 20 VU`, VU `4/20`, S/P `S3/P1`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S3/P1 |
| rate | critical 4 VU; low 20 VU |
| VU/thread | 4/20 |
| duration | 10s |
| dataset | app 1; PG 1 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | 10s; host load 12.70 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- CRITICAL 요청을 유지하면서 LOW 요청만 503 `LOAD_SHED`로 거절하는가
- filter를 끈 arm과 켠 arm의 shed count 차이는 무엇인가
- Dashboard에서 priority별 limit와 shed를 같은 화면으로 읽을 수 있는가

## 조건

| 항목 | 값 |
|---|---|
| commit | `a41f937c` (PR #1160 merge) |
| 실행 | 2026-12-08 |
| application | Docker container 1개 |
| PostgreSQL | Docker container 1개, host port 55432 |
| k6 | host `k6` |
| host load 시작 | 12.70 / 11.40 / 7.87 |
| duration | 10s per arm |
| critical VUs | 4 |
| low VUs | 20 |
| CRITICAL limit | 8 |
| HIGH limit | 12 |
| NORMAL limit | 12 |
| LOW limit | 2 |
| BACKGROUND limit | 2 |
| low path | `GET /api/products?limit=1` |
| critical path | `POST /api/webhooks/paypal` with invalid body |
| critical response | 400, filter admission 경로 확인 |
| auth | 없음, public path만 사용 |

- low limit 2, 20 VU가 상한 초과하도록 설정
- critical VU 4는 CRITICAL limit 8 이하, shed 없는 통과 대상
- disabled arm은 `ATLAS_LOAD_SHEDDING_ENABLED=false`다
- low limit 2는 disabled arm 미사용

## 실행

```sh
# disabled arm
ATLAS_LOAD_SHEDDING_ENABLED=false \
ATLAS_LOAD_SHEDDING_LOW_LIMIT=2 \
docker compose --profile loadtest up -d --build --force-recreate application

BASE_URL=http://127.0.0.1:18080 EXPECT_SHED=false DURATION=10s \
CRITICAL_VUS=4 LOW_VUS=20 k6 run --summary-export /tmp/exp158-disabled.json \
load-tests/priority-load-shedding.js

# enabled arm
ATLAS_LOAD_SHEDDING_ENABLED=true \
ATLAS_LOAD_SHEDDING_DRY_RUN=false \
ATLAS_LOAD_SHEDDING_LOW_LIMIT=2 \
docker compose --profile loadtest up -d --force-recreate application

BASE_URL=http://127.0.0.1:18080 EXPECT_SHED=true DURATION=10s \
CRITICAL_VUS=4 LOW_VUS=20 k6 run --summary-export /tmp/exp158-enabled.json \
load-tests/priority-load-shedding.js
```

## 결과

| arm | critical requests | critical shed | low requests | low shed | low admitted | critical p95 | low p95 |
|---|---:|---:|---:|---:|---:|---:|---:|
| disabled | 1,774 | 0 | 8,102 | 0 | 8,102 | 31.31ms | 39.75ms |
| enabled | 2,307 | 0 | 11,927 | 8,711 | 3,216 | 17.78ms | 17.16ms |

| arm | critical throughput | low admitted throughput | low shed throughput |
|---|---:|---:|---:|
| disabled | 176.71/s | 807.05/s | 0/s |
| enabled | 230.43/s | 321.22/s | 870.08/s |

- enabled arm의 low shed 8,711건은 503 body `LOAD_SHED` 확인 count
- 두 arm 모두 critical shed 0건
- enabled arm의 low admitted 3,216건은 low limit 2 통과 요청
- critical throughput 차이는 arm별 host 상태와 k6 scheduling 차이 포함
- p95는 k6 custom Trend의 95 percentile, filter가 아닌 observed response time

## GUI 근거

- dashboard UID: `atlas-load-shedding-local`
- Grafana image renderer `/render/d-solo` 사용
- panel 4: shed rate by priority, enabled arm 30s 재실행 구간
- panel 3: priority별 in-flight와 limit, 재실행 직후 45s 구간
- 캡처 파일과 sha256은 아래 artifact 표에 기록
- dashboard time range가 run 구간을 포함하지 않으면 빈 panel. 캡처 전 run 구간 확인

![Shed rate by priority](../../load-tests/evidence/exp158/shed-by-priority.png)

![Priority in-flight and limit](../../load-tests/evidence/exp158/inflight-limit.png)

## Artifact

| 파일 | sha256 |
|---|---|
| `exp158-disabled.json` | `e9f389d38b6d10f2e4620004ba1c82ff971b6d707aec63c08b5938ee648fe419` |
| `exp158-enabled.json` | `210d43c83e669fd877373e3d1ddd9ac88daf68423700d0048931eff6b423d51b` |
| `exp158-disabled.log` | `0e6202fb33cce23edae231e18393e26b0a3bab49cc8d43e04edcadacd9e4214d` |
| `exp158-enabled.log` | `69199054ab6c40826a4e0c8cb0f33903117ea7ff144946881fe74a9acbf573f6` |
| `shed-by-priority.png` | `580faa724af69caabbcccbe6a4c47d3e6f9e50342f522cdb452c99494513a9dd` |
| `inflight-limit.png` | `122f8259a20d217f0593a160249086e1b0e72dc3ccc79571a6450644fbdf6499` |

경로: `load-tests/evidence/exp158/`

## 해석

- LOW limit 2에서 low traffic 즉시 shed, critical traffic 통과
- filter를 끈 arm의 low shed 0건, 503은 filter 판정 결과
- critical endpoint의 invalid payload 400도 filter admission count 포함, 503 전환 0건
- low client의 503 수신과 `Retry-After` 1~3초 준수 대상
- HIGH/NORMAL traffic은 이 experiment 범위 밖
- adaptive limit 감소·회복은 단위 test만 검증, 이 부하 run은 limit 2/8 고정에 가까움

## 한계

| 한계 | 내용 |
|---|---|
| 반복 | arm당 1회, 10s |
| host | load average 12.70에서 실행, 다른 container와 CPU 공유 |
| 규모 | application 1개, PostgreSQL 1개 |
| endpoint | invalid webhook과 public product read만 사용 |
| 인증 | buyer/seller JWT 경로 미포함 |
| latency | p95는 k6 observed, server metric summary는 average만 |
| dashboard | panel 3은 run 종료 직후 in-flight 0 |
| 운영 | 이 수치의 SLO·용량 보장 사용 금지 |

## 후속

| 항목 | 기준 |
|---|---|
| clean host 반복 | load average < 4에서 60s, arm당 3회 |
| mixed traffic | checkout, cart, order read를 포함한 비율 |
| multi instance | replica 2 이상에서 instance별 limit 합계 |
| limit tuning | dry-run `would_shed`와 critical p95를 함께 기록 |
| alert | `AtlasCriticalRequestShed`, `AtlasBackgroundShedSustained` firing 조건 확인 |
