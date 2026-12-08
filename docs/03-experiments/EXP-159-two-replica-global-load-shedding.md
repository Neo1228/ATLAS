# EXP-159: 2-replica global load shedding

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `critical 12; low 1`, S/P `S3/P2`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S3/P2 |
| rate | - |
| VU/thread | critical 12; low 1 |
| duration | 15s |
| dataset | app 2; Redis 1; PG 1 |
| 공식 | 공식 미적용 (rate 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | lease TTL not tested |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- 두 application replica가 하나의 Redis global budget을 공유하는가
- global budget 포화 시 critical shed가 발생하고, 비활성 arm은 발생하지 않는가
- global gate가 Redis error 없이 동작하는가

## 조건

| 항목 | 값 |
|---|---|
| commit | `22779b96` (PR #1166 merge) |
| 실행 | 2026-12-08 |
| application | container 2개, nginx 뒤 |
| PostgreSQL | 1개, pool 5 per app |
| Redis | 7.4-alpine 1개 |
| load generator | host k6 |
| host load at lock | 3.25 |
| duration | 15s per arm |
| critical VUs | 12 |
| low VUs | 1 |
| local critical limit | 8 per app |
| local high limit | 8 per app |
| local low limit | 2 per app |
| global critical limit | 4 |
| global high limit | 6 |
| fail-open | true |
| critical path | invalid `POST /api/webhooks/paypal` |
| low path | `GET /api/products?limit=1` |
| auth | public path only |

- disabled arm: `ATLAS_LOAD_SHEDDING_GLOBAL_ENABLED=false`
- enabled arm: 같은 구성, global gate true
- disabled arm의 local limit는 8 per app이므로 12 VU가 두 app에 분산되어 모두 admitted
- enabled arm의 global critical limit 4가 두 app 합계를 제한
- low VU 1은 local low limit 2 이하이므로 global 판정 대상 제외

## 실행

```sh
LOAD_RUN_ID=exp159 LOAD_DURATION=15s LOAD_CRITICAL_VUS=12 LOAD_LOW_VUS=1 \
JDK25_HOME=/opt/homebrew/opt/openjdk@25 \
./load-tests/run-global-load-shedding.sh
```

- `run-global-load-shedding.sh`는 measure-lock을 잡고 두 arm 순차 실행
- compose 파일: `load-tests/compose-global-load-shedding.yaml`
- nginx: `load-tests/evidence/exp159/nginx.conf`
- Prometheus: `load-tests/evidence/exp159/prometheus.yml`
- dashboard: `atlas-load-shedding-local`

## 결과

| arm | critical requests | critical shed | critical admitted | low shed |
|---|---:|---:|---:|---:|
| global disabled | 14,239 | 0 | 14,239 | 0 |
| global enabled | 13,035 | 3,203 | 9,832 | 1 |

| global metric | app-a | app-b |
|---|---:|---:|
| critical admitted | 4,952 | 4,880 |
| critical rejected | 1,555 | 1,645 |
| global failure | 0 | 0 |

- global admitted 합계 9,832는 k6 critical admitted와 일치
- global rejected 합계 3,200은 k6 critical shed 3,203과 3건 차이
- 차이 3건은 scrape 시점과 k6 summary 시점 차이
- global failure 0건
- global limit 4는 초당 처리량 상한이 아니라 **동시에 처리 중인 critical 요청 상한**
- disabled arm은 local limit 8 per app 덕분에 12 VU 모두 수용
- enabled arm은 global 4를 넘는 요청을 503 `LOAD_SHED` 거절

## GUI

- Grafana panel 9: Global admitted/rejected
- `atlas_http_load_shedding_global_total` by priority/result
- 두 app series를 합산한 panel
- 캡처 시각: 2026-12-08 20:41 KST
- time range: enabled arm을 포함한 `now-2m .. now`

![Global admitted and rejected](../../load-tests/evidence/exp159/artifacts/global-admitted-rejected.png)

## Artifact

| 파일 | sha256 |
|---|---|
| `disabled-global.json` | `383ed3c4bf175f8ecfa3fd919e33e141c39f6d80edfdb48a5418408cca9ca988` |
| `enabled-global.json` | `135b16ad60561d4dc8e4db217a154e27fd472bd4292994203c33d43108e6804d` |
| `disabled-global.log` | `9d6621d690b5a722811f764e4b99d6d3277fdf046b88484ca9866334a0b5bd54` |
| `enabled-global.log` | `f486101ed2945da2792c5f0cb8b6938e6f6057ea015933a62a00f5f1a4d1d596` |
| `global-admitted-rejected.png` | `47d1be975add1ee2c5a81559b692b85e1f7cc5474f264f304df64b4f2d0f6bd3` |

경로: `load-tests/evidence/exp159/artifacts/`

## 해석

- global budget은 두 app 합계 4 critical request 동작
- local limit 8 per app은 global disabled arm에서 12 VU 모두 수용
- global enabled arm은 초과분 3,203건 거절
- global failure 0건은 warm-up과 200ms timeout 적용 뒤 측정 결과
- first run에서 cold connection fail_open 11건이 관찰됐고, gate warm-up과 timeout 상향 재측정
- k6 threshold `priority_critical_shed>0`는 global enabled arm만 통과
- low shed 1건은 global이 아닌 local filter의 작은 경계값

## 한계

| 한계 | 내용 |
|---|---|
| 반복 | arm당 1회, 15초 |
| host | load average 3.25, 단일 호스트 |
| image | 두 app container가 같은 host CPU 공유 |
| request | invalid webhook과 public read만 사용 |
| lease | 30초 lease, 15초 run이라 TTL 회수 미검증 |
| multi-host | 실제 네트워크 분리 미검증 |
| dashboard | panel 9는 rate, 개별 instance series는 합산 |
| 운영 | SLO·용량 보장 근거 아님 |

## 후속

| 항목 | 기준 |
|---|---|
| 반복 | 60초, arm당 3회, load <4 |
| lease recovery | app kill 뒤 TTL 회수 실측 |
| fail policy | fail-open/closed 비교 |
| global limit sweep | 2/4/8 critical |
| multi-host | nginx와 app을 다른 host에 배치 |
| alert | global reject와 fail_open firing 확인 |
