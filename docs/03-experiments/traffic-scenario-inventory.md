# 전체 실험 트래픽·시나리오 inventory

- 원본 감사: `docs/03-experiments/traffic-audit-2026-12.jsonl`
- 수치: rate, VU/thread, duration, dataset, S/P, 가정 절 유무
- `-`: 원문에서 찾지 못한 값, 0이나 추정값 아님
- 측정값과 가정값의 판정 기준: 각 EXP와 [capacity-claim-register](../02-decisions/capacity-claim-register.md)
- 재생성: `python3 load-tests/generate-traffic-inventory.py`

| 파일 | rate | VU/thread | duration | dataset | S/P | assumption | gap |
|---|---|---|---|---|---|---|---|
| [EXP-013-gate4-20-minute-calibration.md](EXP-013-gate4-20-minute-calibration.md) | 2.7778 sessions/s | 1 | 10m ×2 + 60s precheck | 10,000 sessions/60m; inventory 1,667/1,667 and 167/1 | - | yes | one VU, single local run; no RPS capacity |
| [EXP-014-id-strategy-comparison.md](EXP-014-id-strategy-comparison.md) | - | - | ~30s SQL | parent 100,000; child 200,000 | - | yes | no HTTP load; single-session insert benchmark |
| [EXP-015-catalog-listing-performance.md](EXP-015-catalog-listing-performance.md) | - | 1 | 3 runs, 400 requests each | 10k/100k products; 100 sellers; 20k/200k SKU | P1/S1 | yes | one VU; request rate not RPS |
| [EXP-016-buyer-checkout-comparison.md](EXP-016-buyer-checkout-comparison.md) | 2.78 sessions/s | 1 | 120s pilot; 60s calibration | seller 1/SKU 2; seller 2/SKU 1 | - | yes | pre-JWT run; needs rerun |
| [EXP-017-write-transaction-failure-matrix.md](EXP-017-write-transaction-failure-matrix.md) | - | 2 workers | - | seller 1, SKU 1, stock 2 | - | yes | 2-worker test only; no throughput measured |
| [EXP-018-read-query-performance.md](EXP-018-read-query-performance.md) | - | - | - | 10k/100k products; 100 sellers; 100/1,000 allocations per seller | P1/S1 | yes | serial SQL only; HTTP/RPS excluded |
| [EXP-019-inventory-batch-lock-order.md](EXP-019-inventory-batch-lock-order.md) | - | 2 workers | - | seller 2, SKU 2, pool capacity 1 | P1/S3 | yes | functional test; excludes RPS and lock wait |
| [EXP-020-settlement-index-selectivity-cost.md](EXP-020-settlement-index-selectivity-cost.md) | - | 1 | - | 100k journals; 100k allocations; 200k entries | - | yes | 20 serial requests per arm |
| [EXP-021-inventory-lock-wait.md](EXP-021-inventory-lock-wait.md) | - | - | up to 15s observer | seller 2, SKU 2, pool capacity 1 | P1/S3 | yes | one test; lock wait ms unrecorded |
| [EXP-022-settlement-app-write-cost.md](EXP-022-settlement-app-write-cost.md) | - | 1 | - | seller 1, SKU 1, stock 100; 100 journals/200 entries | P5/S4 | yes | 1 VU serial; TPS/SLO not applicable |
| [EXP-023-coupon-redemption-capacity.md](EXP-023-coupon-redemption-capacity.md) | - | 32 | - | seller 1, SKU 1, coupon; 128 attempts | P2/S2 | yes | run length unrecorded; burst only |
| [EXP-024-postgres-contention-observation.md](EXP-024-postgres-contention-observation.md) | - | - | - | - | - | yes | 4 samples; no throughput or latency claim |
| [EXP-025-slow-query-detection.md](EXP-025-slow-query-detection.md) | - | - | - | - | - | yes | threshold test only; no load |
| [EXP-026-scheduler-expiry-multi-instance.md](EXP-026-scheduler-expiry-multi-instance.md) | - | - | - | due tickets 10/100/300 | P1/S1 | yes | Testcontainers; no throughput measured |
| [EXP-027-k6-current-auth-and-paypal-order-smoke.md](EXP-027-k6-current-auth-and-paypal-order-smoke.md) | 1 session/s | 1 (single session) | 1s | 1 session; SKU stock 2 | - | yes | 1s smoke; not capacity |
| [EXP-028-catalog-global-listing-sort-index.md](EXP-028-catalog-global-listing-sort-index.md) | - | - | - | 100k products; 100 sellers; 1 SKU each | - | yes | single session; no concurrent traffic |
| [EXP-029-admission-expiry-candidates.md](EXP-029-admission-expiry-candidates.md) | - | - | - | 1,000,000 tickets; 100 sellers × 10,000 SKUs | - | yes | single session; concurrent workers excluded |
| [EXP-030-ci-build-duration.md](EXP-030-ci-build-duration.md) | - | - | 218s gradle step | - | - | yes | CI build time only; no runtime load |
| [EXP-031-public-product-existence-check.md](EXP-031-public-product-existence-check.md) | - | - | - | 100k products; 500k SKUs | - | yes | one EXPLAIN run; JVM/ORM excluded |
| [EXP-032-application-infrastructure-cache-readiness.md](EXP-032-application-infrastructure-cache-readiness.md) | 2.78 sessions/s | VU 미해당: reuses EXP-016 | 120s (reused EXP-016) | 200k orders + 2k reserved; 20k tickets | - | yes | reuses EXP-016; no new load |
| [EXP-033-remote-capacity-matrix.md](EXP-033-remote-capacity-matrix.md) | 2.78/11.12/44.48 sessions/s | 1/2/6 | 120s per run | - | P1/S1 | yes | generator shares 4-vCPU runner; drops 0.49% |
| [EXP-034-sre-reliability-validation-plan.md](EXP-034-sre-reliability-validation-plan.md) | 2.78 sessions/s | VU 미해당: plan only | - | - | - | yes | plan only; no new execution |
| [EXP-035-single-node-limit-and-horizontal-scaling.md](EXP-035-single-node-limit-and-horizontal-scaling.md) | 5/10/20 it/s (30/60/120 HTTP RPS) | 48→192 | - | 200 sellers; 100k products; 200k SKUs | - | yes | single host; DB saturates at 20 it/s |
| [EXP-036-catalog-keyword-trigram-index.md](EXP-036-catalog-keyword-trigram-index.md) | - | - | - | 100k products | - | yes | query plan only; no load |
| [EXP-037-tiny-node-to-scale-out.md](EXP-037-tiny-node-to-scale-out.md) | 10/20/40 it/s | 48→192 at 40 it/s | 120s | 2M products; 4M SKUs; 2,000 sellers | - | yes | single host; synthetic 2M catalog |
| [EXP-038-scale-out-limits-and-infra.md](EXP-038-scale-out-limits-and-infra.md) | 40/80/160 it/s | 192→768 at 160 it/s | - | - | - | yes | local stack; no production capacity claim |
| [EXP-039-request-db-cost-and-headroom.md](EXP-039-request-db-cost-and-headroom.md) | - | - | 60s | 2M products | - | yes | 60s run; measured not offered rate |
| [EXP-040-auth-throttle-cost.md](EXP-040-auth-throttle-cost.md) | - | - | - | - | - | yes | SQL microbenchmark; no HTTP load |
| [EXP-041-payment-external-fx-dependency.md](EXP-041-payment-external-fx-dependency.md) | - | - | - | - | P2/S2 | yes | 10 samples; stub FX, no load |
| [EXP-042-db-concurrency-guard-audit.md](EXP-042-db-concurrency-guard-audit.md) | - | - | - | - | P1/S1 | yes | local single host; no pool saturation |
| [EXP-043-settlement-db-failure-atomicity.md](EXP-043-settlement-db-failure-atomicity.md) | - | - | - | - | - | yes | 4 tests; no throughput measurement |
| [EXP-044-flash-sale-inventory-contention.md](EXP-044-flash-sale-inventory-contention.md) | - | - | - | stock 50; hot-row stock 1,000,000 | P2/S3 | yes | service path, no HTTP; n=1 |
| [EXP-045-settlement-balance-index.md](EXP-045-settlement-balance-index.md) | - | - | - | 4,600 settlement_entry rows | - | yes | 4,600 rows; single plan comparison |
| [EXP-046-metrics-scrape-full-scan.md](EXP-046-metrics-scrape-full-scan.md) | - | - | - | - | - | yes | query count calculated; scrape load unmeasured |
| [EXP-047-webhook-history-scan.md](EXP-047-webhook-history-scan.md) | - | - | - | 200,000 history rows | - | yes | 200k rows; single plan comparison |
| [EXP-048-refund-retry-and-error-details.md](EXP-048-refund-retry-and-error-details.md) | - | - | - | - | - | yes | code audit; no load |
| [EXP-049-domain-consistency-batch.md](EXP-049-domain-consistency-batch.md) | - | - | - | - | - | yes | code audit; no throughput |
| [EXP-050-toxiproxy-postgres-fault-probe.md](EXP-050-toxiproxy-postgres-fault-probe.md) | 20 req/s | max 40 | 10s ×3 | - | - | yes | local 10s probes; not SLA |
| [EXP-051-login-herd-connection-nesting.md](EXP-051-login-herd-connection-nesting.md) | 25/40/50/100/200/300 req/s | preAllocated 100 / max 3,000 | 20s per stage | 400 buyer accounts | P2/S1 | yes | VU count and warmup unstated; single host. |
| [EXP-052-admission-expiry-cursor-multi-replica.md](EXP-052-admission-expiry-cursor-multi-replica.md) | - | - | - | 1,000 keys, 1 ticket each | - | yes | Three replicas; no offered load parameters. |
| [EXP-053-inventory-location-failure-load.md](EXP-053-inventory-location-failure-load.md) | 1,000 reservations/s; 250-1,000 orders/s | 100 last-unit / max 1,000 | 30s | capacity 16,500/location or 33,000 | - | yes | n=1 profiles; k6 VU ceiling hit. |
| [EXP-054-location-split-allocation.md](EXP-054-location-split-allocation.md) | - | - | - | 70 orders; 3 locations; A70/B65 | - | yes | Policy comparison, no load or timing measured. |
| [EXP-055-stock-lock-strategy-comparison.md](EXP-055-stock-lock-strategy-comparison.md) | - | 100 and 32 threads | - | stock 1 and 2,000 | - | yes | Harness removed; not reproducible. |
| [EXP-056-order-inventory-recovery-capacity.md](EXP-056-order-inventory-recovery-capacity.md) | - | 1-32 pollers | - | 1,000 workflows; 3 SKU lines | P2/S3 | yes | Backlog drain, no offered arrival rate. |
| [EXP-057-checkout-recovery-index.md](EXP-057-checkout-recovery-index.md) | - | - | - | 100,000 checkouts; 50,000 cancel-pending | - | yes | Query plans only; no load parameters. |
| [EXP-058-order-reservation-submit-capacity.md](EXP-058-order-reservation-submit-capacity.md) | - | 1-32 concurrent callers | - | 1,000 workflows/cell; 3 SKU lines | P2/S3 | yes | Service probe; concurrency is not VUs. |
| [EXP-059-order-reservation-load-and-idempotent-replay.md](EXP-059-order-reservation-load-and-idempotent-replay.md) | 50/250/1,000 per s | max 20/1,000/4,000/10,000 | 5s or 30s | 3 SKU lines; 1-2 locations | P2/S3 | yes | n=1 per row; host shared with app. |
| [EXP-060-hot-sku-admission-gate.md](EXP-060-hot-sku-admission-gate.md) | 100/300/500/1,000/2,000 orders/s | 300-3,000 | 10s warmup + 20s | 1 location; stock 100; 1 SKU | P2/S3 | yes | Run variance up to 2.28x; single host. |
| [EXP-061-event-log-fanout-and-replay.md](EXP-061-event-log-fanout-and-replay.md) | 500-10,000 writes/s | VU 미해당: writer 4 connections, consumer 3-12 | 30s (one 45s) | synthetic events; 3,200-300,836 | P5/S4 | yes | Synthetic; 500/s and 7-day are proposals. |
| [EXP-062-admission-gate-paired-comparison.md](EXP-062-admission-gate-paired-comparison.md) | 1,000 and 2,000 orders/s | VU 미해당: EXP-060 paired baseline | 10s warmup + 30s | 1 SKU; stock 100 | - | yes | Baseline from another session; CPU overcommit. |
| [EXP-063-redis-gate-failopen-and-paired-rerun.md](EXP-063-redis-gate-failopen-and-paired-rerun.md) | 2,000/s | VU 미해당: EXP-060 paired baseline | 10s warmup + 30s | 1 SKU; stock 100 | - | yes | n=1-4; fail-open cause unconfirmed. |
| [EXP-064-location-fault-convergence.md](EXP-064-location-fault-convergence.md) | - | 12 threads | - | 100 orders; stock 40/location | - | yes | Memory-model storm; no wall-clock load. |
| [EXP-065-claim-cancel-race.md](EXP-065-claim-cancel-race.md) | - | 12 threads | - | 40 orders; 2 locations | - | yes | Concurrency assertions only; no rate. |
| [EXP-066-db-outage-convergence.md](EXP-066-db-outage-convergence.md) | - | 12 threads | - | 80 orders; stock 40/location | - | yes | n=1 per condition; state convergence. |
| [EXP-067-event-consumer-contract.md](EXP-067-event-consumer-contract.md) | - | - | ~9s | 6 workflows | - | yes | Deterministic contract test, no load. |
| [EXP-068-stage-evidence-map.md](EXP-068-stage-evidence-map.md) | - | - | - | 777 tests | - | yes | Evidence mapping; no experiment executed. |
| [EXP-069-ci-shard-imbalance.md](EXP-069-ci-shard-imbalance.md) | - | - | - | 120 classes; 73 containers | - | yes | CI timing analysis; no load run. |
| [EXP-070-real-stack-fault-injection.md](EXP-070-real-stack-fault-injection.md) | 40/s | 64 threads | 14s | 560 orders; stock 40/location | - | yes | n=1 per fault; no resource limits. |
| [EXP-071-production-like-fault-injection.md](EXP-071-production-like-fault-injection.md) | 50/s | VU 미해당: harness not in repo | 40s fault window | stock 1,000,000 per warehouse | - | yes | 재측정 가능성/실행 단위 확인 |
| [EXP-072-kafka-outage-relay.md](EXP-072-kafka-outage-relay.md) | 30 reservations/s (~60 events/s) | VU 미해당: producer 1 | 70s | 2,100 reservations | - | yes | n=1 per Kafka scenario. |
| [EXP-073-paypal-sandbox-payouts-response-shapes.md](EXP-073-paypal-sandbox-payouts-response-shapes.md) | - | - | - | 6 Sandbox payouts | - | yes | Provider probe; no load or timing. |
| [EXP-074-slow-test-forensics.md](EXP-074-slow-test-forensics.md) | - | - | - | 115 test classes | - | yes | Forensics; local timing, CI unverified. |
| [EXP-075-ci-pipeline-reliability.md](EXP-075-ci-pipeline-reliability.md) | - | - | - | 300 CI runs | - | yes | CI log analysis, no load. |
| [EXP-076-shard-balance.md](EXP-076-shard-balance.md) | - | - | - | 111 runs; 142 classes | - | yes | Simulation from CI data; no load. |
| [EXP-077-payout-dispatch-provider-integration.md](EXP-077-payout-dispatch-provider-integration.md) | - | - | tests 3.5-7.7s | 1 payout; 10,000 KRW | S0/P0 | yes | Single fake-PayPal integration test. |
| [EXP-078-relay-lease-length.md](EXP-078-relay-lease-length.md) | 30 reservations/s | VU 미해당: producer 1 | 70s | - | - | yes | n=2 per lease length. |
| [EXP-079-expiry-sweep-bound.md](EXP-079-expiry-sweep-bound.md) | - | - | - | 120,000 sweep rows | - | yes | Single-session EXPLAIN; no concurrency. |
| [EXP-080-seller-statement-index.md](EXP-080-seller-statement-index.md) | - | - | - | 200 sellers; 400k captures; 150k journals | - | yes | Single-session EXPLAIN; synthetic data. |
| [EXP-081-paypal-double-vs-sandbox.md](EXP-081-paypal-double-vs-sandbox.md) | - | - | - | 108 requests; 24 orders; 4 approved | - | yes | Sandbox probe; no load. |
| [EXP-082-event-consumer-contract.md](EXP-082-event-consumer-contract.md) | - | - | - | 18/36 events per test | - | yes | Deterministic tests; no load. |
| [EXP-083-reorder-idempotency-retention.md](EXP-083-reorder-idempotency-retention.md) | - | - | - | 1k-10M rows | - | yes | Storage sizing; no load parameters. |
| [EXP-084-test-redundancy-audit.md](EXP-084-test-redundancy-audit.md) | - | - | - | 999 tests; 169 classes | - | yes | Test audit; no experiment workload. |
| [EXP-085-fault-injection-repeated.md](EXP-085-fault-injection-repeated.md) | 40/s | 64 threads | 14s per run; n=5 | 560 orders; stock 40/location | P2/S3 | yes | Single host; nine conditions. |
| [EXP-086-admission-k-ttl-and-authorize-window.md](EXP-086-admission-k-ttl-and-authorize-window.md) | - | - | 100 cells; 15.2 min wall | K/TTL grid; synthetic buyers | - | yes | Virtual clock; not wall-clock load. |
| [EXP-087-fault-injection-network-disk-multi-app.md](EXP-087-fault-injection-network-disk-multi-app.md) | 40/s | 64 threads | - | 560 orders; stock 40/location | - | yes | n=5 per condition; single host. |
| [EXP-088-paypal-definitive-rejection-and-authorization-expiry.md](EXP-088-paypal-definitive-rejection-and-authorization-expiry.md) | - | - | - | - | - | yes | Mock PayPal; zero Sandbox calls. |
| [EXP-089-kafka-outage-repeated.md](EXP-089-kafka-outage-repeated.md) | 20 workflows/s (~40 events/s) | VU 미해당: producer 1, consumer group 1 | 10s + outage + 20s | workflow v1/v2; 3 partitions | - | yes | n=5; 10-minute outage excluded. |
| [EXP-090-admission-lock-failure-and-tombstone-size.md](EXP-090-admission-lock-failure-and-tombstone-size.md) | - | 30 threads | 12.8s | 900 joins; 50k tickets | - | yes | Shared-host lock probe; observed ~70/s. |
| [EXP-091-kafka-first-delivery-order.md](EXP-091-kafka-first-delivery-order.md) | 20 workflows/s | VU 미해당: producer 1, consumer group 1 | pause 20s | 1,000 workflows/run; 2,000 events | - | yes | R-condition matrix; no S/P profile. |
| [EXP-092-admission-tombstone-purge-and-live-ticket.md](EXP-092-admission-tombstone-purge-and-live-ticket.md) | - | - | - | 100k/1M/5M tickets | - | yes | Synthetic SQL; no sustained load. |
| [EXP-093-return-window-and-inspection-deadline.md](EXP-093-return-window-and-inspection-deadline.md) | - | - | - | - | - | yes | Pre-registered; zero runs executed. |
| [EXP-094-paypal-sandbox-rejection-rules-and-authorization-webhooks.md](EXP-094-paypal-sandbox-rejection-rules-and-authorization-webhooks.md) | - | - | 68 min (07:06-08:14Z) | 15 mutations; 8+ authorizations | - | yes | Sandbox probe; no load. |
| [EXP-095-fault-injection-deep-cells.md](EXP-095-fault-injection-deep-cells.md) | - | - | - | 560 requests; stock 40/location | - | yes | 131 runs; inherits EXP-087 load model. |
| [EXP-096-operator-identity-maker-checker.md](EXP-096-operator-identity-maker-checker.md) | - | - | - | 1,048 tests | - | yes | Security rule tests; no load. |
| [EXP-097-ci-observation.md](EXP-097-ci-observation.md) | - | - | - | 253 attempts; 239 runs | S0-S3 | yes | S labels are CI time windows. |
| [EXP-099-redis-admission-control-test-flake.md](EXP-099-redis-admission-control-test-flake.md) | - | - | - | 250-400 per arm; 43 CI runs | - | yes | Flake reproduction; no offered rate. |
| [EXP-100-kafka-first-delivery-fix-real-stack.md](EXP-100-kafka-first-delivery-fix-real-stack.md) | 20 workflows/s | VU 미해당: producer 1, consumer group 1 | 50s trials; pause20 | 2,000 events/run; 2 locations | - | yes | 35 of 45 planned trials completed. |
| [EXP-101-account-authentication-promise-matrix.md](EXP-101-account-authentication-promise-matrix.md) | - | - | - | - | - | yes | No load, rate, VU, or duration; promise matrix. |
| [EXP-102-payout-sandbox-e2e-and-q013-closure.md](EXP-102-payout-sandbox-e2e-and-q013-closure.md) | - | - | - | 15 payouts, 3 runs | - | yes | No rate/VU; sandbox E2E only. |
| [EXP-103-balance-report-id-crosswalk-real-sandbox.md](EXP-103-balance-report-id-crosswalk-real-sandbox.md) | - | - | - | 133 transactions; 39-row CSV | - | yes | No rate/VU; ID crosswalk only. |
| [EXP-104-fault-injection-closeout.md](EXP-104-fault-injection-closeout.md) | - | - | - | app 2, location 2, PostgreSQL 3 | P2/S3 | yes | Fault-injection closeout; no offered rate. |
| [EXP-105-experiment-gap-closeout.md](EXP-105-experiment-gap-closeout.md) | - | - | - | - | - | yes | Gap closeout only; no load test. |
| [EXP-106-scheduler-hikari-pool-starvation.md](EXP-106-scheduler-hikari-pool-starvation.md) | 20/60/200 req/s | VUS 300 / maxVUS 800 (open mode) | 30s (10s warmup) | 40,000 products, 80,000 SKU | - | yes | Arrival-rate VUs not stated; 40 VU preliminary. |
| [EXP-107-balance-report-import-scale.md](EXP-107-balance-report-import-scale.md) | - | - | - | 10-9,999 rows | S4/P5 | yes | Import benchmark; computed 4,719 rows/s. |
| [EXP-108-dependency-slowness-thread-saturation.md](EXP-108-dependency-slowness-thread-saturation.md) | catalog 20/s; webhook 1-8/s; location 10-40/s | max 1,500 | 5s+25s+15s cells | 2,000 products, 4,000 SKU | - | yes | Per-cell arrival rates; no single dominant rate. |
| [EXP-109-resilience-reapproach.md](EXP-109-resilience-reapproach.md) | location 20/s | VU 미해당: 1,498 Sandbox calls | - | 1,498 Sandbox calls | - | yes | No load run; real Sandbox calls only. |
| [EXP-110-recovery-worker-pool-clean-rerun.md](EXP-110-recovery-worker-pool-clean-rerun.md) | 60/200 req/s | VUS 300 / maxVUS 800 (open mode) | 30s (10s warmup) | 3,000 rows per job type | - | yes | Arrival-rate VUs unstated. |
| [EXP-111-ledger-integrity-durability.md](EXP-111-ledger-integrity-durability.md) | - | - | - | settlement journal/entry | - | yes | No rate/VU; cost tests n=5-8. |
| [EXP-112-queue-wakeup-lock-crossdb-alternatives.md](EXP-112-queue-wakeup-lock-crossdb-alternatives.md) | 60/30/5/2 jobs/s | VU 미해당: queue job producer | 10 min (60s warmup) | 5 queues; 500k/250k/100k history | - | yes | Queue job rates; no RPS/. |
| [EXP-113-account-notification-delivery-and-audit-stream.md](EXP-113-account-notification-delivery-and-audit-stream.md) | 0.116 TPS assumed | VU 미해당: signup counts | 60s/120s windows | 20/48 signups per arm | P2/S1 | yes | Signup counts, not RPS. |
| [EXP-114-seller-statement-projection-and-transition-signals.md](EXP-114-seller-statement-projection-and-transition-signals.md) | - | - | - | 9.7M ledger entries | - | yes | pgbench tps results; no offered rate. |
| [EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md](EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md) | - | concurrency 8 | - | 9.7M entries, 4 sellers | - | yes | Concurrency only; no offered rate. |
| [EXP-116-audit-table-append-only-guards.md](EXP-116-audit-table-append-only-guards.md) | - | pgbench c=1/8 | 3s warm + 10s | 16 audit tables | P2/S1 | yes | Concurrency only; no offered rate. |
| [EXP-117-distributed-upgrade-candidates-reproduction.md](EXP-117-distributed-upgrade-candidates-reproduction.md) | - | - | - | - | - | yes | Reproduction judgment; no load run. |
| [EXP-118-multi-instance-assumption-audit.md](EXP-118-multi-instance-assumption-audit.md) | 200/s, 2,000/s | VU 미해당: 90 burst threads / 100 races | 90s / 100s | stock 1,000 | - | yes | 재측정 가능성/실행 단위 확인 |
| [EXP-119-paypal-request-id-retention.md](EXP-119-paypal-request-id-retention.md) | - | - | - | n=3 runs | - | yes | Correctness runs; no rate. |
| [EXP-120-shopping-assistant-search-and-tool-safety.md](EXP-120-shopping-assistant-search-and-tool-safety.md) | - | - | - | 120 products, 64 queries | S0 | yes | Offline search evaluation; no load. |
| [EXP-121-seller-return-refund-recommendation.md](EXP-121-seller-return-refund-recommendation.md) | - | - | - | 60 labels | - | yes | Offline rule evaluation; no load. |
| [EXP-122-local-qwen-live-model-evaluation.md](EXP-122-local-qwen-live-model-evaluation.md) | - | - | - | 20 injections, 17 tasks, 60 returns | - | yes | Model eval; no load. |
| [EXP-123-product-search-candidate-pruning-at-scale.md](EXP-123-product-search-candidate-pruning-at-scale.md) | - | - | - | 10k/100k/300k products | - | yes | Query latency benchmark; no offered rate. |
| [EXP-124-assistant-reply-language-without-extra-generation.md](EXP-124-assistant-reply-language-without-extra-generation.md) | - | - | - | - | - | yes | Model eval; no load. |
| [EXP-125-assistant-korean-add-request-repair.md](EXP-125-assistant-korean-add-request-repair.md) | - | - | - | - | - | yes | Model eval; no load. |
| [EXP-126-product-search-common-gram-top-tier.md](EXP-126-product-search-common-gram-top-tier.md) | - | - | - | 100k/300k products, 64 queries | - | yes | SQL benchmark; no offered RPS. |
| [EXP-127-multi-account-low-stock-hoarding-mitigations.md](EXP-127-multi-account-low-stock-hoarding-mitigations.md) | - | 4 hoarder + 4 buyer | 780s | stock 5, SKU 1 | - | yes | Hold-time scenario; no RPS. |
| [EXP-128-paypal-transaction-and-webhook-pull-reconciliation.md](EXP-128-paypal-transaction-and-webhook-pull-reconciliation.md) | 20,000 captures/day | VU 미해당: 20,000 captures/day | - | - | - | yes | Daily assumption only; no load run. |
| [EXP-129-payment-provider-phase-claim-multi-instance.md](EXP-129-payment-provider-phase-claim-multi-instance.md) | - | - | - | - | - | yes | Correctness tests; no rate. |
| [EXP-130-ops-resilience.md](EXP-130-ops-resilience.md) | 60 req/min; 20 writes/s | VU 미해당: ops target | 10 min | ledger 1,000 rows | - | yes | Targets only; not production SLA. |
| [EXP-131-hot-sku-order-coordinator-ceiling-baseline.md](EXP-131-hot-sku-order-coordinator-ceiling-baseline.md) | 500/1000/2000 req/s | max 3,000 | 20s | stock 100, SKU 1 | - | yes | 2000/s arm aborted; only 500/1000. |
| [EXP-132-two-jvm-payment-capture-remeasurement.md](EXP-132-two-jvm-payment-capture-remeasurement.md) | - | - | - | 100 operations; SKU stock 120 | - | yes | 100 operations per arm; no rate. |
| [EXP-133-seller-ledger-lock-wait-before-after-v10.md](EXP-133-seller-ledger-lock-wait-before-after-v10.md) | - | W=4 writers | - | 392,000 ledger entries | P5/S4 | yes | Lock-wait microbenchmark; no offered rate. |
| [EXP-134-kafka-consumer-crash-duplicate-effect.md](EXP-134-kafka-consumer-crash-duplicate-effect.md) | - | - | - | 20 events, K=5 | - | yes | Event count only; no rate. |
| [EXP-135-product-search-http-mixed-load.md](EXP-135-product-search-http-mixed-load.md) | 25 rps search; 25 writes/s | SEARCH_VUS 8 / max 24 | 8s warm + 30s | 100k products + 120 | P2/S2 | yes | VUs unstated; single run. |
| [EXP-136-payment-failover-buyer-db-stop.md](EXP-136-payment-failover-buyer-db-stop.md) | - | - | 63s | 1 order, SKU 1 | - | yes | Single arm; no sustained load. |
| [EXP-137-statement-parallel-query-vs-writes.md](EXP-137-statement-parallel-query-vs-writes.md) | - | 4 readers + 4 writers | 2s ramp + 10s | 5.3M entries | - | yes | Concurrency arms; no offered rate. |
| [EXP-138-hot-sku-admission-queue-and-waiting-ux.md](EXP-138-hot-sku-admission-queue-and-waiting-ux.md) | 2,000 checkout/s assumed; 200 concurrent | 200 | - | stock 100, K=10 | - | yes | 200 concurrent; 2,000/s only assumed. |
| [EXP-139-flash-sale-catalog-read-path.md](EXP-139-flash-sale-catalog-read-path.md) | 1,000 rps | VUS 1,000 | 60s | 100k products, 200k SKU | - | yes | k6 VUs unstated. |
| [EXP-140-pgvector-semantic-search-cost-without-embedding-provider.md](EXP-140-pgvector-semantic-search-cost-without-embedding-provider.md) | 300 search/s assumed | VU 미해당: assumed 300/s, no load | - | 100,120 products | - | yes | Assumed load; no load run. |
| [EXP-141-hot-sku-bucket-split.md](EXP-141-hot-sku-bucket-split.md) | 2,000 req/s | max 3,000 | 60s | stock 1,000 | P2/S3 | yes | All four criteria missed. |
| [EXP-142-seller-balance-checkpoint-long-transaction-stall.md](EXP-142-seller-balance-checkpoint-long-transaction-stall.md) | 10 tx/s | VU 미해당: 3 SQL sessions | 60s/120s stall | 100,000 entries | - | yes | 재측정 가능성/실행 단위 확인 |
| [EXP-143-kafka-real-mode-repro.md](EXP-143-kafka-real-mode-repro.md) | 20 workflows/s | VU 미해당: relay producer | - | 2,000 events per trial | - | yes | No load duration/warmup stated. |
| [EXP-144-exp-115-ledger-driver-rewrite-and-392k-direction.md](EXP-144-exp-115-ledger-driver-rewrite-and-392k-direction.md) | - | - | - | 392,000 / 4,392,000 entries | P5/S4 | yes | RPS not applicable; driver rewrite. |
| [EXP-145-hot-sku-precheck-2000-baseline.md](EXP-145-hot-sku-precheck-2000-baseline.md) | 2,000 req/s | max 3,000 | 60s | stock 1,000 | P2/S3 | yes | Nearest arm 1,890.5/s, below target. |
| [EXP-146-two-instance-chaos-slo-matrix.md](EXP-146-two-instance-chaos-slo-matrix.md) | 2/s | 8 | 120s control; 60-150s fault | - | - | yes | Fault runs contaminated load1 >12. |
| [EXP-147-outbox-bloat-retention-60m.md](EXP-147-outbox-bloat-retention-60m.md) | 1,000 writes/s | VU 미해당: psql writer 1 session | 60 min | 200,000 accounts | - | yes | Single 60-min run. |
| [EXP-148-hot-sku-cpu-profile.md](EXP-148-hot-sku-cpu-profile.md) | 2,000 req/s | 40 threads | 60s | stock 1,000 | - | yes | VU counts unstated; generator arms excluded. |
| [EXP-149-status-polling-and-observability-overhead.md](EXP-149-status-polling-and-observability-overhead.md) | 2,000 req/s | MAX_VUS 6000 | 60s | stock 1,000 | P2/S3 | yes | Targets unmet; 1,715.4/s max. |
| [EXP-150-hot-sku-polling-k6-memory.md](EXP-150-hot-sku-polling-k6-memory.md) | 2,000 req/s | MAX_VUS 6,000 | 60s | stock 1,000 | - | yes | Completion unmet at 1,815.6/s. |
| [EXP-151-hot-sku-2k-5s-polling-gui.md](EXP-151-hot-sku-2k-5s-polling-gui.md) | 2,000 req/s | preAllocatedVUs 300; maxVUs 6000 | 60s | stock 1,000 | - | yes | Single clean run; VUs tuned. |
| [EXP-152-hot-sku-resource-webhook-batch.md](EXP-152-hot-sku-resource-webhook-batch.md) | 2,000 req/s | preAllocatedVUs 600 | 60s | stock 1,000 | - | yes | Single clean run; resource sizing. |
| [EXP-153-webhook-delivery-and-batch-2-instance.md](EXP-153-webhook-delivery-and-batch-2-instance.md) | 2,000/s; up to 2,600/s | preAllocatedVUs 600 | 10s warm + 60s | stock 1,000 | - | yes | Delivery p95 50.58s with one worker. |
| [EXP-154-webhook-jitter-and-retry-budget.md](EXP-154-webhook-jitter-and-retry-budget.md) | 2,000 req/s | preAllocated 300 / max 3,000 (hot-sku default) | 10s warm + 60s | stock 1,000 | - | yes | 재측정 가능성/실행 단위 확인 |
| [EXP-155-kafka-pause20-before-after.md](EXP-155-kafka-pause20-before-after.md) | 20 workflows/s | VU 미해당: 20 workflows/s producer | 50s | 2,000 events per run | - | yes | Sequential blocks; host load differs. |
| [EXP-156-hot-sku-multi-sku-gate.md](EXP-156-hot-sku-multi-sku-gate.md) | 2,000/s | max 3,000/6,000 | 60s | SKU 10; stock 1,000 | S3/P2 | yes | VU sensitivity arm; n=1 |
| [EXP-157-hot-sku-multi-sku-jfr.md](EXP-157-hot-sku-multi-sku-jfr.md) | 2,000/s | max 3,000 | 60s | SKU 10; stock 1,000 | S3/P2 | yes | JFR overhead; performance arm excluded |
| [EXP-158-authn-authorization-observation-ab.md](EXP-158-authn-authorization-observation-ab.md) | 2,000/s | max 3,000 | 60s | SKU 10; stock 1,000 | S3/P2 | yes | clean pair; p95 first pair not reproduced |
| [EXP-158-prioritized-load-shedding.md](EXP-158-prioritized-load-shedding.md) | critical 4 VU; low 20 VU | 4/20 | 10s | app 1; PG 1 | S3/P1 | yes | 10s; host load 12.70 |
| [EXP-159-openai-multi-provider-smoke.md](EXP-159-openai-multi-provider-smoke.md) | - | - | 2 calls | OpenAI; unreachable provider | S0/P0 | yes | provider smoke; no load |
| [EXP-159-two-replica-global-load-shedding.md](EXP-159-two-replica-global-load-shedding.md) | - | critical 12; low 1 | 15s | app 2; Redis 1; PG 1 | S3/P2 | yes | lease TTL not tested |
| [EXP-160-location-cell-isolation.md](EXP-160-location-cell-isolation.md) | 20 req/s | VU 미해당: 64 client threads | 20s | cell 2; PG 2 | S2/P2 | yes | 재측정 가능성/실행 단위 확인 |
| [EXP-161-catalog-search-redis-cache.md](EXP-161-catalog-search-redis-cache.md) | 30/s | 24 | 30s | 200 seller × 500 product | S1/P2 | yes | TTL 60s experiment |
| [EXP-161-kafka-ha-broker-failure.md](EXP-161-kafka-ha-broker-failure.md) | - | 1 producer event | - | Kafka 3 broker; RF 3 | S0/P0 | yes | app load 0 |
| [EXP-162-capacity-model-validation.md](EXP-162-capacity-model-validation.md) | 30/s model | VU 미해당: model only | - | existing EXP values | S1/P2 | yes | new load 0 |
| [EXP-162-redis-sentinel-failover.md](EXP-162-redis-sentinel-failover.md) | - | - | - | Redis 1+1; Sentinel 3 | S0/P0 | yes | app e2e 0 |
| [EXP-163-redis-sentinel-app-failover.md](EXP-163-redis-sentinel-app-failover.md) | 100/s | max 500 | 60s | app 1; Redis 3+2 | S3/P2 | yes | app 1; n=1 |
| [EXP-164-hot-path-jfr-flamegraph.md](EXP-164-hot-path-jfr-flamegraph.md) | 300/s | max 500 | 60s | app 1; PG 1; location 1 | S3/P2 | yes | PENDING 8,434 |
| [EXP-165-catalog-cache-singleflight.md](EXP-165-catalog-cache-singleflight.md) | 30/s | 24 | 30s | 200 seller × 500 product | S1/P2 | yes | lock TTL 2s; loader 11s |
| [EXP-166-hot-path-allocation-profile.md](EXP-166-hot-path-allocation-profile.md) | 300/s | max 500 | 60s | app 1; PG 1; location 1 | S3/P2 | yes | PENDING 7,918 |
| [EXP-167-recovery-allocation-and-settled-rerun.md](EXP-167-recovery-allocation-and-settled-rerun.md) | 300/s | max 500 | 60s | app 1; PG 1; location 1 | S3/P2 | yes | warmup만 settle, 측정 후 PENDING 8,859 |
| [EXP-168-location-http-client-ab.md](EXP-168-location-http-client-ab.md) | 300/s | max 500 | 60s | app 1; PG 1; location 1 | S3/P2 | yes | 순차 A/B, n=1 arm |
| [EXP-169-location-http-client-crossover.md](EXP-169-location-http-client-crossover.md) | 300/s | max 500 | 60s | app 1; PG 1; location 1 | S3/P2 | yes | client별 n=2, 순차 교차 |
| [EXP-170-location-http-client-prewarmed-randomized.md](EXP-170-location-http-client-prewarmed-randomized.md) | 300/s | max 500 | 60s | app 1; PG 1; location 1 | S3/P2 | yes | randomized block, client별 n=2 |
| [EXP-171-host-load-503-profile.md](EXP-171-host-load-503-profile.md) | 300/s | max 500 | 60s | app 1; PG 1; location 1 | S3/P2 | yes | host load 3.72–8.31, client별 n=1 |
| [EXP-172-critical-burst-limit.md](EXP-172-critical-burst-limit.md) | 300/s | max 500 | 60s | app 1; PG 1; location 1 | S3/P2 | yes | limit별 n=2, host load 5.59–8.42 |
| [EXP-173-compact-shed-body.md](EXP-173-compact-shed-body.md) | 300/s | max 500 | 60s | app 1; PG 1; location 1 | S3/P2 | yes | limit 1, host load 2.16–7.48 |
| [EXP-174-critical-wait.md](EXP-174-critical-wait.md) | 300/s | max 500 | 60s | app 1; PG 1; location 1 | S3/P2 | yes | limit 1, host load 3.04–5.99 |
| [EXP-175-critical-limit-thread-budget.md](EXP-175-critical-limit-thread-budget.md) | 300/s | max 500 | 60s | app 1; PG 1; location 1 | S3/P2 | yes | host load 5.91–11.82, limit별 n=2 |
| [EXP-176-virtual-threads.md](EXP-176-virtual-threads.md) | 300/s | max 500 | 60s | app 1; PG 1; location 1 | S3/P2 | yes | host load 4.09–5.99, arm별 n=1 |
| [EXP-177-split-location-remote-e2e.md](EXP-177-split-location-remote-e2e.md) | - | - | 82s | seller 1; SKU 1; location 2 (A=2, B=3); order 1 (qty 4) | S0/P0 | yes | run 1회, host load1 6.93, 출고 이후 split remote 제외 |
| [EXP-178-hot-table-query-plans-at-scale.md](EXP-178-hot-table-query-plans-at-scale.md) | N/A | 1 | plan 측정(질의당 6회) | 100k/1M/3M orders | - | yes | RPS not applicable; EXPLAIN 측정, 10M 미적재 |
| [EXP-179-refund-money-invariants.md](EXP-179-refund-money-invariants.md) | closed-loop | 8/32/64 connections | 10s x 3 x 7 x 3; 30s x 7 | PG 1; capture 10,007원 라운드별 1 | P1/S1 | yes | host load1 10.5–30.9, 칸별 n=3, 앱 없는 SQL 수준 |
| [EXP-180-hot-sku-4a-hypotheses.md](EXP-180-hot-sku-4a-hypotheses.md) | 2,000/s (ramp 0→2,000/10s) | pre 300 / max 3,000 (D 1,500) | 60s x 12 runs | SKU 1; stock 1,000 (B 0); location 1 | S3/P2 | yes | 단일 노트북, 팔당 n=3(C 2), dropped run 사이 변동 0.00~4.50%, 503 1.7~13% |
| [EXP-181-hot-sku-4a-shed-limit.md](EXP-181-hot-sku-4a-shed-limit.md) | 2,000/s | pre 300 / max 3,000 | 60s x 52 runs (유효 판정 15) | SKU 1; stock 1,000; location 1; critical-limit 8/16/24/32/36 | S3/P2 | yes | 단일 노트북, 조건 3단계(aiops 31개 → 0개, 게이트 host → VM load1), 팔당 유효 n=3, 503 0.48~9.8% |
| [EXP-182-post-shipment-split-location-return-e2e.md](EXP-182-post-shipment-split-location-return-e2e.md) | - | - | 139s | seller 1; SKU 1; location 2 (A=2, B=3); order 1 (qty 4); shipment 2 | S0/P0 | yes | run 1회, 락 획득 시 load1 13.31, 금액 한 조합, 장애 주입 제외 |
| [EXP-183-saga-pattern-and-service-split-study.md](EXP-183-saga-pattern-and-service-split-study.md) | saga 100/s 고정 도착 12s; checkout 2.78 sessions/s + search 30 rps | saga worker 8; checkout k6 fixed 6; search 8 | saga run당 부하 12s + 수렴 대기 x 123 run(54 + #1245 69, 변형 a2와 d2와 진단 72 run 추가, 증거 run 29 별도); 간섭 팔당 60s checkout(검색 100s) x 18 run(유효 11) + 재캡처 3 run | 100k product, 200 seller; saga 합성 단계 서비스 3개, saga 약 1,200건/run | S2/P2 | yes | saga 행렬 123/123 실행(54 + #1245 69), 간섭 유효 쌍 n 1~2, 단일 노트북, 무효 run 7개 원인 미확인 |
| [EXP-184-mutation-testing-money-stock.md](EXP-184-mutation-testing-money-stock.md) | N/A: 요청 부하 0건(테스트 실행) | PIT thread 2 | 범위 13개, PIT 합계 약 3분 | 운영 클래스 13개 범위 mutant 1,804개(1차 기준선, M3은 메서드 20개), STRONGER | N/A | yes | 요청 부하 0건(테스트 품질 측정), rate N/A, 단일 호스트 load1 3~6 |
| [EXP-185-idempotency-contract-conformance.md](EXP-185-idempotency-contract-conformance.md) | N/A: 요청 부하 0건(기능 계약 검증) | 16-way same Idempotency-Key (R3), 시나리오당 요청 3~16건 | 2회, 2026-12-10 05:59~06:02·06:20~06:22 KST | 12 endpoint; tenant 2; key 길이 7종; PayPal MockWebServer | S0/P0 | yes | 기능 계약 검증이라 rate 미해당; 단일 호스트; JVM 1개라 인스턴스 간 경쟁 제외 |
| [EXP-186-saga-crash-point-enumeration.md](EXP-186-saga-crash-point-enumeration.md) | N/A(요청률 개념 0건, 상태 공간 열거) | 1 thread(결정적 재생) | 약 3분 45초(실행 920건) | seller 1; SKU 1; 지점마다 새 fixture; 경계 197 | S0/P0 | yes | 단일 JVM, rate 개념 없음(상태 공간 열거), 실스택 kill -9는 3시나리오 1회 |
| [EXP-187-scale-cold-cache-and-partial-index-write-cost.md](EXP-187-scale-cold-cache-and-partial-index-write-cost.md) | N/A | 1 / 8 / 32 | plan 측정(warm 5회, cold 5표본) 3M·10M + pgbench 60s x 33 runs(3 cell, 폐기 0) | 3M/10M orders(6개 표); refund pool 185,163 | - | yes | RPS not applicable; DB 수준 실험, W-A 동시성 32와 W-C 측정 0건, host page cache 못 비움 |
| [EXP-188-online-migration-lock-safety.md](EXP-188-online-migration-lock-safety.md) | N/A | 24 부하 연결 + 표본 수집 1 + Flyway 1 = 28 connections | 파일별 1회(기준선 25s + 적용 + 직후), 팔 12개 | PG 18.6 2,811MB; payment_attempt 1M, order_item 1M, settlement_journal 1M, settlement_entry 2M, settlement_seller_allocation 1M, admission_ticket 1M, buyer_checkout 700k | - | yes | 단일 노트북, 파일별 n=1, A2 시작 VM load1 10.80 게이트 초과, 480 ops/s 합성 부하, 콜드 캐시 0건 |
| [EXP-189-settlement-projection-distributed.md](EXP-189-settlement-projection-distributed.md) | 원장 항목 400/s(분개 100/s), burst 1,184/s 60s; 조회 50/s | pgbench 8 clients; k6 constant-arrival-rate 50/s | cell당 n=3 run, run 하나 90초(앞 15초 제외); 실스택 10회(정상, 중복 3,000건, 역전 7,900건, consumer 90초 중지, broker 120초 중지, burst 60s) | 판매자 1,000명(상위 1%가 트래픽 50%), partition 12, 원장 크기는 EXP 본문 표 | S2/P2 | yes | 단일 호스트, 보강 창 clean 쌍 5개(시작 load1 < 8)에서 H4b 판정, H1·H2 clean steady run 0개, 쌍 7~10은 데이터 확인 뒤 추가(규칙 밖 판단) |
| [EXP-190-catalog-search-read-model.md](EXP-190-catalog-search-read-model.md) | 검색 50/100/500건/s + 쓰기 50건/s 60초; burst 3배(쓰기 150건/s, 검색 1,500건/s) 계획 | 검색 k6 constant-arrival-rate(64 라벨 질의, limit 5), 쓰기 20 | 기준 쓰기 2 run, 후보 3종 x 검색 p95 run 2회(교대 A,B,C,A,B,C), 장애 주입 run 각 1회, run당 60초 | 300,120 products(가정 1,000만 건의 축소, 근거는 EXP 본문) | S1/P1 | yes | 단일 호스트, 보강 창 run 시작 load1 12.30~26.60(스택 자체 부하, 사전 등록 8 미만 미달), 후보당 2회, 500건/s 포화, burst, replay, 관련도 일치율 실행 0건 |
| [EXP-191-notification-consumer-group-inbox.md](EXP-191-notification-consumer-group-inbox.md) | 알림 200건/s + 감사 300건/s 60초, burst 3배 60초 | consumer thread 3~12, 생성기 SQL 1 | run당 1~8분(14개 run) | 계정 60,000, partition 12, RF 3 | S2/P2 | yes | 단일 호스트, 대부분 load1 12 초과 시작, 사전 등록 n 미달 4칸(H1 n=1, H3 n=2, H6 n=1, H7 n=1) |
| [EXP-192-choreography-3broker-recheck.md](EXP-192-choreography-3broker-recheck.md) | saga 100/s 12s, burst 300/s 60s 계획 | role당 2 instance(예약, 결제, 원장 서비스 JVM) | run당 부하 12s + 수렴 대기 최대 120s(burst 180s); 유효 20/54 run | saga 약 1,200건/run, 서비스별 PostgreSQL | S2/P2 | yes | 유효 20 run 전부 시작 load 게이트 초과(오염 표기)와 증거 9 run, 셀당 n=1~3, burst, X6, base 대조군 실행 0건 |
| [EXP-218-reservation-http-transport.md](EXP-218-reservation-http-transport.md) | 추정 300/150/75/50/25건/s 중 공통 안정 속도 | k6 300 VU, 최대 500 | 조건당 120초 입력 + 60초 마감, A/A 3쌍, A/B 10쌍 예정 | SKU 1개, 초기 1,000,000개, 주문당 1개 | S3/P2 | yes | 합성 A/B 전송과 재고 대사 및 실 GUI 확인, 정본 성능 미측정 |
| [EXP-219-billing-recovery-isolation.md](EXP-219-billing-recovery-isolation.md) | - | - | B1 공통 마감 S+84초(실행), 비교 조건은 계획 | B1 활성 구독 25건, 대조 3건, 승인 대기 8건(실행) | S0/P0 | yes | rate와 VU 미해당, B1 기능 재현과 Grafana 시각 증거 확인, 유휴 Docker 조건으로 반복 지연 비교 미실행, 용량 주장 미해당 |
| [EXP-221-rollout-db-budget.md](EXP-221-rollout-db-budget.md) | 추정 40 starts/s 고정 도착; A/B 부하 측정 0회 | 추정 k6 48→80 VU | 추정 60s 예열 + 180s 부하 + 120s 정리; 각 토폴로지 AB/BA/AB | 추정 1,000 상품, 2,000 SKU, 1,440 합성 구매자; 독립 위치 1개 | - | yes | 동일 DB 조회 68건과 이전 세션 0 확인; 통합, 분리 DB, 부하 및 장애 미실행 |
| [EXP-222-payment-drain-handoff.md](EXP-222-payment-drain-handoff.md) | L 2세션/초(추정), P 단일 경계 | L 8 VU, P 앱 JVM 2개 | L 웜업 30초, 본 측정 180초, 3쌍 계획 | 합성 구매자, P 재고 1개, L 재고 1,000개 | S0/P0 | yes | P5a 단건 정합성 확인, 전체 대조와 결제 포함 부하 미실행, 용량 주장 제외 |
| [EXP-223-ad-multi-order-attribution.md](EXP-223-ad-multi-order-attribution.md) | 고정 도착률 없음(완료 후 다음 호출) | 명시 스레드 1개 또는 8개, 자동 1개, 경합 연결 2개(계획) | AB/BA 교대 4쌍, 조건당 100입찰 웜업 제외(계획) | 조건당 1,000입찰, 토큰별 1, 2, 20건 주문과 무매칭, 경합 순서별 100회(추정) | S0/P0 | yes | 부하 실행하지 않음. 귀속 일치와 잠금 비용 검증용 합성 시나리오, 운영 용량 주장 미해당 |
| [EXP-224-ad-adjustment-scaling.md](EXP-224-ad-adjustment-scaling.md) | N/A: 정합성 진단, 용량 부하 0회 | N/A: 용량 동시성 미계측 | 복구 시험 1회, 소량 파일럿 1쌍 | 합성 이력 10건과 변경 12건; 200/600 페이지 | S0/none | yes | A/B 첫 페이지와 복구만 확인; 전체 용량 행렬 미실행, 용량 주장 미해당 |
| [EXP-225-ad-daily-close-recovery.md](EXP-225-ad-daily-close-recovery.md) | N/A: UTC 날짜별 복구 작업 | 계획: JVM 1개, 마감 작업 1개 또는 경합 2개 | 축소 수동 호출 1회차, 실제 30초 주기 미측정 | 축소: 4캠페인 × 3일과 전환 36건, 균등과 편중 각 4쌍(예열 제외) | S0/P0 | yes | 단위와 계약 45건, PostgreSQL 40건, 축소 재생 1건, Compose 재기동과 Grafana 2장 검증, 본부하 미측정 |
| [EXP-226-subscription-state-race.md](EXP-226-subscription-state-race.md) | - | - | - | 합성 구독 1건, 청구서 2건(Compose 스모크) | S0/none | yes | 격리 계약 검증과 진단 시계열; 용량 주장 미해당 |
| [EXP-227-approval-reentry.md](EXP-227-approval-reentry.md) | - | - | - | - | S0/P0 | yes | 기능·장애 검증, 부하 실측 0건과 용량 주장 미해당 |
| [EXP-228-ledger-audit-contention.md](EXP-228-ledger-audit-contention.md) | 예비 40건/초, 매입과 환불 1:1(추정) | 앱 1, 2, 4대, 앱당 실행 스레드 40개(추정) | 예열 30초 + 도착 65초 + 추적 30초(추정) | 분개 2.2만, 22.2만, 100만 건, 판매자 100명(추정) | - | yes | 소형 거래 확정과 부분 게시 검증. 전용 자원 미달로 9셀 부하 미측정 |
| [EXP-229-fx-freshness-handoff.md](EXP-229-fx-freshness-handoff.md) | N/A: 단위 계약 검증, 운영 요청률 미측정 | 가상 시계 독자 8개와 갱신자 1개 | 세대 교체 1,000회, 두 앱 비교 0회 | 17,200원, 1,332.4원/USD 및 1,340원/USD | S0/P0 | yes | 타 Testcontainer로 전용 실행 차단, 실제 DB 경합과 부하 6쌍 미실행 |
| [EXP-230-eda-p1-shadow-reconciliation.md](EXP-230-eda-p1-shadow-reconciliation.md) | 알림 100건/s + 감사 100건/s, duplicate 3,000건 replay | 앱 JVM 2대, consumer JVM 3대+rebalance 1대, consumer thread 1 | dup 10초, reverse 10초, stop-resume 20초, rebalance 40초, broker 40초(중지 20초), poison 30초 | 계정 50,000개, 알림, 감사 각 1,000~4,000건 | S0/P0 | yes | P1 shadow, 장애 검증, steady 최대 처리량, 운영 SLO 측정 아님 |
| [EXP-231-process-manager-cutover-load.md](EXP-231-process-manager-cutover-load.md) | W1 checkout 100 세션/s(300 요청/s), W2 결제 제출 50 세션/s(200 요청/s) | 24 VU, arm당 3회 | 각 workload 60초, warm-up 20초와 15초 제외 | run마다 새 PostgreSQL, 판매자 1명, SKU 2개, 구매자 24명 합성 | S0/P0 | yes | provider 호출 0건, 결과 반영 단계는 부하 경로 밖, 단일 호스트 3회 반복 |
| [EXP-232-separate-runtime-verification.md](EXP-232-separate-runtime-verification.md) | - | - | 126s(정지 시나리오), 결제 시나리오 70~80s | seller 시나리오당 1~2; location 2 (A=2, B=3); 구매 수량 4 | S0/P0 | yes | run 1회, 시작 load1 기록 0건, 네트워크 단절과 앱 JVM 정지 제외, 만료는 시각 픽스처 |
| [EXP-233-real-paypal-load-and-fault.md](EXP-233-real-paypal-load-and-fault.md) | - | 3 worker(순차), 구매자 계정 worker당 1 | 부하 193.5s, 환불 11.5s, 장애 run당 약 2~3분 | 주문 40건과 환불 13건(부하); 주문 6건과 환불 4건(장애); SKU 1개, 단가 1,000원 | S0/P0 | yes | 단일 호스트, run 1~3회, 실제 Sandbox 승인 시간이 지배, 장애 run 2건은 호스트 load1 오염, order_payment_process와 Kafka 경로 제외 |
| [EXP-234-kafka-order-path-saturation.md](EXP-234-kafka-order-path-saturation.md) | - | worker 2~3(Kafka, 주문 단위 결제), 포화 3~24 단계 | Kafka run당 약 2분, 주문 단위 결제 약 30초, 포화 단계당 20s | 주문 20건과 환불 10건(Kafka); campaign 주문 6건과 환불 2건; 이전 release 주문 4건과 환불 2건; SKU 1개, 단가 1,000원 | S0/P0 | yes | 단일 호스트, run 1~4회, 실제 Sandbox 승인 시간이 지배, 포화 6-worker 2단계는 호스트 load1 오염, 단일 broker와 pause 1종 |
| [EXP-235-readmodel-separation-and-network-partition.md](EXP-235-readmodel-separation-and-network-partition.md) | - | - | 구간당 정지 전 10s, 정지 약 70s, 정지 후 15s; 단절 20s | 상품 약 1,050; 원장 항목 8,508; 판매자 24; location 2 (A=2, B=3) | S0/P0 | yes | 단일 호스트, run 1회, 단일 broker, 합성 분개는 SQL 픽스처, app PostgreSQL 단절 제외, 시간 값은 host load 오염 구간 포함 |
| [EXP-236-saga-crash-flake.md](EXP-236-saga-crash-flake.md) | N/A(요청률 개념 0건, 상태 공간 열거) | 시험 스레드 1개(재현 조건에서 scheduler 스레드 4개 경합) | class 전체 1회 약 50~75초, 필터 run 약 11초 | seller 1; SKU 1; 지점마다 새 fixture; CANCEL_AFTER_APPROVAL_LOCAL 68 지점 | S0/P0 | yes | 단일 호스트, 자연 조건 재현 0회, 기전은 증폭 조건에서만 재현, CPU 압박 조건 실행 0건 |
| [EXP-237-db-partition-sigterm-kafka.md](EXP-237-db-partition-sigterm-kafka.md) | - | 3 worker(순차), 환불 4건·5건 동시 요청 | dbpartition 약 3분(단절 20초 2회), sigterm 약 2~3분(정상 종료 2회), kafka 3 broker 약 3분(broker stop 20초 1회) | 시나리오마다 주문 6건과 환불 4건; kafka 3 broker는 주문 20건과 환불 10건; SKU 1개, 단가 1,000원 | S0/P0 | yes | 단일 호스트, 시나리오별 run 1회, dbpartition과 kafka3는 호스트 load1 오염 구간 포함, broker 1개 stop만 관찰, SIGTERM 30초 초과 종료 제외 |
| [EXP-238-campaign-flagoff-and-dup-event.md](EXP-238-campaign-flagoff-and-dup-event.md) | - | campaign 주문 3 worker(구매자 3명), 중복 시험 producer 1개 | campaign 주문과 환불 약 31s, 중복 시험 class당 약 8s | campaign 주문 6건과 환불 2건; 중복 시험 record 2개 | S0/P0 | yes | 단일 호스트, flag false run 1회, campaign run은 호스트 load1 오염(시간 값 맥락용), 중복 시험은 producer와 publisher 계층만 확인, LOAD_SHED는 EXP-234 인용 |
| [EXP-239-redeploy-kill-and-readmodel-rollback.md](EXP-239-redeploy-kill-and-readmodel-rollback.md) | - | 재배포 1 worker(순차), rollback 상품 쓰기 12건 순차 | 재배포 kill 약 1분 40초, read model rollback 약 1분 40초 | 주문 2건과 환불 1건; 상품 12건과 추가 1건; SKU 1개, 단가 1,000원 | S0/P0 | yes | 단일 호스트, 시나리오별 run 1회, 재배포 kill은 기동 1.5초 1곳(clean window, run 중 시간 표본 0건), 원본 앱 flag 기본값 false 시작, 검색 정확도와 순위 품질 비교 0건 |
| [EXP-240-default-event-path-and-last-faults.md](EXP-240-default-event-path-and-last-faults.md) | - | 기본 경로 2 worker, Kafka 장애 2 worker, 주문 단위 결제 2 worker와 추가 계정 2명 | 기본 경로 약 1분 30초, Kafka 장애 각 약 3분(broker stop 20초 1회), 주문 단위 결제 약 1분 | 기본 경로 주문 4건과 환불 2건; Kafka 장애 주문 6건과 환불 4건; 주문 단위 결제 주문 2건, 환불 1건, 취소 1건, 만료 1건; V41 원장 항목 2건과 투영 1행 | S0/P0 | yes | 단일 호스트, 시나리오별 run 1회, 모든 run 호스트 load1 오염 구간, broker 2개 정지 run payment topic 중복 record 2건과 inbox duplicate 2건, campaign 취소와 만료는 결제 전 RESERVED 주문만, 만료는 만료 시각 이동, V41 재기동 Flyway 검증 오류 |

## 집계

| 항목 | 값 |
|---|---:|
| 실험 파일 | 205 |
| rate 미기록 | 105 |
| VU/thread 미기록 | 79 |
| 가정/공식 절 미기재 | 0 |
| rate는 있으나 VU 미기재 | 0 |
| rate와 VU 모두 미기재 | 79 |

### rate는 있으나 VU가 없는 문서

| 파일 | rate | gap |
|---|---|---|

### rate와 VU가 모두 없는 문서

- 위 문서는 기능·장애·CI·모델 평가 중심; 본문에 `S0/P0`와 `용량 주장 미해당` 명시
- 부하 실험에서 두 값이 모두 없는 경우 표의 gap을 다음 재측정 우선순위로 상향

## VU 산식

```text
L               = rate × p95_s
preAllocatedVUs = max(1, ceil(L × 1.2))
maxVUs          = max(preAllocatedVUs, ceil(rate × p99_s))
per_generator   = ceil(rate / generators)
polling_vus     = ceil(admitted × poll_interval_s / generators) + 100
```

- `L`: Little's law 동시 처리 수, p50 대신 p95/p99 사용
- `preAllocatedVUs`: 시작 시 미리 만드는 VU, 부족 시 k6가 `maxVUs`까지 증설
- generator N대 구성: k6의 rate는 전체 rate, 각 generator의 담당분은 `rate/N`
- polling VU: admitted 수와 poll 간격으로 산정, submit VU와 같은 값 사용 금지
- 문서에 VU만 있고 산식이 없는 경우 `측정 VU`로 분류(`산식 VU` 아님), 표에서 구분
- 실제 예: EXP-151 `preAllocatedVUs=300`, `maxVUs=6000`; EXP-152/153 `preAllocatedVUs=600`; EXP-060/145/149 `maxVUs=3000`.
