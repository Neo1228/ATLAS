# EXP-033: PostgreSQL/Hikari capacity test

> **원자료 보관 정책:** 이 문서의 표가 측정 결과의 정본. k6 summary, EXPLAIN JSON 같은 원자료는 재현 시 로컬 재생성, 저장소 커밋 제외(용량과 노이즈 때문)

**상태:** Two remote 4-vCPU synthetic runs complete ,  no production capacity/SLO claim

## 목적과 경계

Use existing Compose, k6, Prometheus, Hikari metrics

Before pool sizing change or cache addition

Runs executed on GitHub Actions, not the user's laptop

Workload: existing one-seller checkout flow

Not measured: review/wishlist read QPS, repeated-key cache hit rate

## Environment and method

- GitHub Actions `ubuntu-latest`; `docker info`: 4 CPUs, 15.61 GiB memory
- Existing Compose stack
  - PostgreSQL 18.6, app observability profile, Prometheus
  - Postgres exporter, Mailpit, k6
- Sequential rates: 2.78 / 11.12 / 44.48 synthetic checkout sessions/s
- Fresh DB/ephemeral services per run, 120 seconds each
- Scale: 1×/4×/16× EXP-016 baseline
- Initial run `44155788679` used fixed VUs 1/1/4. Adjusted run `44164690046` used VUs 1/2/6 from observed per-rate p99 × arrival rate × 1.5 headroom
- Prometheus scrape interval 5 seconds
- Hikari active/pending: maxima of sampled gauges, not continuous peaks
- Raw summaries: `initial`, `adjusted`

## k6 results

| Offered sessions/s | VUs initial / adjusted | HTTP RPS initial / adjusted | Completed / planned initial → adjusted | Dropped initial → adjusted | Session p50 / p95 / p99 ms initial → adjusted | Checkout errors |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 2.78 | 1 / 1 | 8.27 / 8.28 | 334/334 → 334/334 | 0 → 0 | 28/55/72.01 → 26/57/71 | 0 / 0 |
| 11.12 | 1 / 2 | 33.02 / 32.98 | 1333/1335 → 1334/1335 | 2 → 1 | 18/39/61.68 → 19/41/69 | 0 / 0 |
| 44.48 | 4 / 6 | 130.49 / 130.25 | 5307/5338 → 5312/5338 | 31 → 26 | 13/31/89 → 16/37/117.78 | 0 / 0 |

- VU headroom: high-rate drops 31 → 26
- **26/5,338 = 0.49%** of planned iterations still dropped
- Constant-arrival rate not fully sustained, no clean capacity ceiling

## Hikari and expiry metrics (adjusted run)

| Offered sessions/s | App target up | Hikari sampled active max | Pool max | Pending max | Timeouts | Expiry changed series | Expiry sweep duration max (admission / checkout / order) |
| ---: | ---: | ---: | ---: | ---: | ---: | --- | ---: |
| 2.78 | 1 | 1 | 10 | 0 | 0 | 0 / 0 / 0 | 17 / 181 / 179 ms |
| 11.12 | 1 | 1 | 10 | 0 | 0 | 0 / 0 / 0 | 28 / 164 / 167 ms |
| 44.48 | 1 | 2 | 10 | 0 | 0 | 0 / 0 / 0 | 23 / 190 / 189 ms |

- `hikaricp.connections.active` sampled every 5 seconds, brief peaks may be missed
- **No observed Hikari queueing/timeouts**
- Sampled windows include achieved ~130 HTTP RPS workload
- Pool saturation proof not established
- Hikari config unchanged, runtime metric max 10

- Run recorded one Prometheus application target (`up=1`) per scenario
- Hikari timeouts zero, expiry workers no due rows
- `changed{workflow}` counters explicit zero values
- Timer values: idle sweeps, not loaded expiry throughput

- Aggregate Prometheus HTTP p95 query mixes setup and all routes
- Not interpreted as buyer-route SLO
- k6 session p95 above: primary workload measurement

## Decision and limitations

- **Do not increase Hikari or add Redis/Caffeine from these results**
- Sampled pool: 0 pending/0 timeouts, at most 2/10 active connections
- Workload synthetic, generator drops persist at top rate
- **Do not add local cache yet**
  - Checkout does not exercise the review/wishlist existence query
  - Actual read QPS, hot-key ratio, DB RTT, cross-instance invalidation tolerance unknown
  - EXP-031's 0.064ms SQL-only existence query insufficient for application cache benefit
- No PostgreSQL CPU or connection headroom metric persisted
- Not a database saturation test
- k6 generator shares same 4-vCPU VM with app/Postgres/Prometheus, can be the limiter
- Lower-bound synthetic workload evidence only
- Not users/sec, production throughput, HTTP SLO, maximum capacity
- Pool/cache change requires read-heavy workload and repeatable on-runner result
  - No dropped iterations, Hikari pending/timeout, DB CPU/connection headroom

## Reproduction and source data

- Manual workflow only: [Application capacity probe](../../.github/workflows/application-load-probe.yml)
- Shell runner: [`run-exp033-capacity-matrix.sh`](../../load-tests/run-exp033-capacity-matrix.sh)
- Runs: [initial `44155788679`](https://github.com/Neo1228/ATLAS/actions/runs/44155788679), [adjusted `44164690046`](https://github.com/Neo1228/ATLAS/actions/runs/44164690046)
- Each scenario tears down Compose volumes; no user or production data is used
