# 전체 실험 트래픽·시나리오 inventory

- 원본 감사: `docs/03-experiments/traffic-audit-2026-12.jsonl`
- 수치: rate, VU/thread, duration, dataset, S/P, 가정 절 유무
- `-`는 원문에서 찾지 못한 미기록 값; 0/추정값 미사용
- 측정값과 가정값의 판정은 각 EXP와 [capacity-claim-register](../02-decisions/capacity-claim-register.md)를 기준
- 표 초안 생성: `python3 load-tests/generate-traffic-inventory.py`

|파일|rate|VU/thread|duration|dataset|S/P|assumption|gap|
|---|---|---|---|---|---|---|---|
|[EXP-013-gate4-20-minute-calibration.md](EXP-013-gate4-20-minute-calibration.md)|2.7778 sessions/s| 1 |10m ×2 + 60s precheck|10,000 sessions/60m; inventory 1,667/1,667 and 167/1|-|yes|one VU, single local run; no RPS capacity|
|[EXP-014-id-strategy-comparison.md](EXP-014-id-strategy-comparison.md)|-| None |~30s SQL|parent 100,000; child 200,000|-|yes|no HTTP load; single-session insert benchmark|
|[EXP-015-catalog-listing-performance.md](EXP-015-catalog-listing-performance.md)|-| 1 |3 runs, 400 requests each|10k/100k products; 100 sellers; 20k/200k SKU|P1/S1|yes|one VU; request rate not RPS|
|[EXP-016-buyer-checkout-comparison.md](EXP-016-buyer-checkout-comparison.md)|2.78 sessions/s| 1 |120s pilot; 60s calibration|seller 1/SKU 2; seller 2/SKU 1|-|yes|pre-JWT run; needs rerun|
|[EXP-017-write-transaction-failure-matrix.md](EXP-017-write-transaction-failure-matrix.md)|-| 2 workers |-|seller 1, SKU 1, stock 2|-|yes|2-worker test only; no throughput measured|
|[EXP-018-read-query-performance.md](EXP-018-read-query-performance.md)|-| None |-|10k/100k products; 100 sellers; 100/1,000 allocations per seller|P1/S1|yes|serial SQL only; HTTP/RPS excluded|
|[EXP-019-inventory-batch-lock-order.md](EXP-019-inventory-batch-lock-order.md)|-| 2 workers |-|seller 2, SKU 2, pool capacity 1|P1/S3|yes|functional test; excludes RPS and lock wait|
|[EXP-020-settlement-index-selectivity-cost.md](EXP-020-settlement-index-selectivity-cost.md)|-| 1 |-|100k journals; 100k allocations; 200k entries|-|no|20 serial requests per arm|
|[EXP-021-inventory-lock-wait.md](EXP-021-inventory-lock-wait.md)|-| None |up to 15s observer|seller 2, SKU 2, pool capacity 1|P1/S3|yes|one test; lock wait ms unrecorded|
|[EXP-022-settlement-app-write-cost.md](EXP-022-settlement-app-write-cost.md)|-| 1 |-|seller 1, SKU 1, stock 100; 100 journals/200 entries|P5/S4|yes|1 VU serial; TPS/SLO not applicable|
|[EXP-023-coupon-redemption-capacity.md](EXP-023-coupon-redemption-capacity.md)|-| 32 |-|seller 1, SKU 1, coupon; 128 attempts|P2/S2|yes|run length unrecorded; burst only|
|[EXP-024-postgres-contention-observation.md](EXP-024-postgres-contention-observation.md)|-| None |-|-|-|yes|4 samples; no throughput or latency claim|
|[EXP-025-slow-query-detection.md](EXP-025-slow-query-detection.md)|-| None |-|-|-|no|threshold test only; no load|
|[EXP-026-scheduler-expiry-multi-instance.md](EXP-026-scheduler-expiry-multi-instance.md)|-| None |-|due tickets 10/100/300|P1/S1|yes|Testcontainers; no throughput measured|
|[EXP-027-k6-current-auth-and-paypal-order-smoke.md](EXP-027-k6-current-auth-and-paypal-order-smoke.md)|1 session/s| 1 (single session) |1s|1 session; SKU stock 2|-|yes|1s smoke; not capacity|
|[EXP-028-catalog-global-listing-sort-index.md](EXP-028-catalog-global-listing-sort-index.md)|-| None |-|100k products; 100 sellers; 1 SKU each|-|yes|single session; no concurrent traffic|
|[EXP-029-admission-expiry-candidates.md](EXP-029-admission-expiry-candidates.md)|-| None |-|1,000,000 tickets; 100 sellers × 10,000 SKUs|-|yes|single session; concurrent workers excluded|
|[EXP-030-ci-build-duration.md](EXP-030-ci-build-duration.md)|-| None |218s gradle step|-|-|yes|CI build time only; no runtime load|
|[EXP-031-public-product-existence-check.md](EXP-031-public-product-existence-check.md)|-| None |-|100k products; 500k SKUs|-|yes|one EXPLAIN run; JVM/ORM excluded|
|[EXP-032-application-infrastructure-cache-readiness.md](EXP-032-application-infrastructure-cache-readiness.md)|2.78 sessions/s| VU 미해당: reuses EXP-016 |120s (reused EXP-016)|200k orders + 2k reserved; 20k tickets|-|yes|reuses EXP-016; no new load|
|[EXP-033-remote-capacity-matrix.md](EXP-033-remote-capacity-matrix.md)|2.78/11.12/44.48 sessions/s| 1/2/6 |120s per run|-|P1/S1|yes|generator shares 4-vCPU runner; drops 0.49%|
|[EXP-034-sre-reliability-validation-plan.md](EXP-034-sre-reliability-validation-plan.md)|2.78 sessions/s| VU 미해당: plan only |-|-|-|yes|plan only; no new execution|
|[EXP-035-single-node-limit-and-horizontal-scaling.md](EXP-035-single-node-limit-and-horizontal-scaling.md)|5/10/20 it/s (30/60/120 HTTP RPS)| 48→192 |-|200 sellers; 100k products; 200k SKUs|-|no|single host; DB saturates at 20 it/s|
|[EXP-036-catalog-keyword-trigram-index.md](EXP-036-catalog-keyword-trigram-index.md)|-| None |-|100k products|-|no|query plan only; no load|
|[EXP-037-tiny-node-to-scale-out.md](EXP-037-tiny-node-to-scale-out.md)|10/20/40 it/s| 48→192 at 40 it/s |120s|2M products; 4M SKUs; 2,000 sellers|-|no|single host; synthetic 2M catalog|
|[EXP-038-scale-out-limits-and-infra.md](EXP-038-scale-out-limits-and-infra.md)|40/80/160 it/s| 192→768 at 160 it/s |-|-|-|yes|local stack; no production capacity claim|
|[EXP-039-request-db-cost-and-headroom.md](EXP-039-request-db-cost-and-headroom.md)|-| None |60s|2M products|-|yes|60s run; measured not offered rate|
|[EXP-040-auth-throttle-cost.md](EXP-040-auth-throttle-cost.md)|-| None |-|-|-|no|SQL microbenchmark; no HTTP load|
|[EXP-041-payment-external-fx-dependency.md](EXP-041-payment-external-fx-dependency.md)|-| None |-|-|P2/S2|yes|10 samples; stub FX, no load|
|[EXP-042-db-concurrency-guard-audit.md](EXP-042-db-concurrency-guard-audit.md)|-| None |-|-|P1/S1|yes|local single host; no pool saturation|
|[EXP-043-settlement-db-failure-atomicity.md](EXP-043-settlement-db-failure-atomicity.md)|-| None |-|-|-|yes|4 tests; no throughput measurement|
|[EXP-044-flash-sale-inventory-contention.md](EXP-044-flash-sale-inventory-contention.md)|-| None |-|stock 50; hot-row stock 1,000,000|P2/S3|yes|service path, no HTTP; n=1|
|[EXP-045-settlement-balance-index.md](EXP-045-settlement-balance-index.md)|-| None |-|4,600 settlement_entry rows|-|yes|4,600 rows; single plan comparison|
|[EXP-046-metrics-scrape-full-scan.md](EXP-046-metrics-scrape-full-scan.md)|-| None |-|-|-|yes|query count calculated; scrape load unmeasured|
|[EXP-047-webhook-history-scan.md](EXP-047-webhook-history-scan.md)|-| None |-|200,000 history rows|-|yes|200k rows; single plan comparison|
|[EXP-048-refund-retry-and-error-details.md](EXP-048-refund-retry-and-error-details.md)|-| None |-|-|-|yes|code audit; no load|
|[EXP-049-domain-consistency-batch.md](EXP-049-domain-consistency-batch.md)|-| None |-|-|-|yes|code audit; no throughput|
|[EXP-050-toxiproxy-postgres-fault-probe.md](EXP-050-toxiproxy-postgres-fault-probe.md)|20 req/s| max 40 |10s ×3|-|-|yes|local 10s probes; not SLA|
|[EXP-051-login-herd-connection-nesting.md](EXP-051-login-herd-connection-nesting.md)|25/40/50/100/200/300 req/s| preAllocated 100 / max 3,000 |20s per stage|400 buyer accounts|P2/S1|yes|VU count and warmup unstated; single host|
|[EXP-052-admission-expiry-cursor-multi-replica.md](EXP-052-admission-expiry-cursor-multi-replica.md)|-| None |-|1,000 keys, 1 ticket each|-|no|Three replicas; no offered load parameters|
|[EXP-053-inventory-location-failure-load.md](EXP-053-inventory-location-failure-load.md)|1,000 reservations/s; 250-1,000 orders/s| 100 last-unit / max 1,000 |30s|capacity 16,500/location or 33,000|-|no|n=1 profiles; k6 VU ceiling hit|
|[EXP-054-location-split-allocation.md](EXP-054-location-split-allocation.md)|-| None |-|70 orders; 3 locations; A70/B65|-|no|Policy comparison, no load or timing measured|
|[EXP-055-stock-lock-strategy-comparison.md](EXP-055-stock-lock-strategy-comparison.md)|-| 100 and 32 threads |-|stock 1 and 2,000|-|no|Harness removed; not reproducible|
|[EXP-056-order-inventory-recovery-capacity.md](EXP-056-order-inventory-recovery-capacity.md)|-| 1-32 pollers |-|1,000 workflows; 3 SKU lines|P2/S3|yes|Backlog drain, no offered arrival rate|
|[EXP-057-checkout-recovery-index.md](EXP-057-checkout-recovery-index.md)|-| None |-|100,000 checkouts; 50,000 cancel-pending|-|no|Query plans only; no load parameters|
|[EXP-058-order-reservation-submit-capacity.md](EXP-058-order-reservation-submit-capacity.md)|-| 1-32 concurrent callers |-|1,000 workflows/cell; 3 SKU lines|P2/S3|yes|Service probe; concurrency is not VUs|
|[EXP-059-order-reservation-load-and-idempotent-replay.md](EXP-059-order-reservation-load-and-idempotent-replay.md)|50/250/1,000 per s| max 20/1,000/4,000/10,000 |5s or 30s|3 SKU lines; 1-2 locations|P2/S3|yes|n=1 per row; host shared with app|
|[EXP-060-hot-sku-admission-gate.md](EXP-060-hot-sku-admission-gate.md)|100/300/500/1,000/2,000 orders/s| 300-3,000 |10s warmup + 20s|1 location; stock 100; 1 SKU|P2/S3|yes|Run variance up to 2.28x; single host|
|[EXP-061-event-log-fanout-and-replay.md](EXP-061-event-log-fanout-and-replay.md)|500-10,000 writes/s| VU 미해당: writer 4 connections, consumer 3-12 |30s (one 45s)|synthetic events; 3,200-300,836|P5/S4|yes|Synthetic; 500/s and 7-day are proposals|
|[EXP-062-admission-gate-paired-comparison.md](EXP-062-admission-gate-paired-comparison.md)|1,000 and 2,000 orders/s| VU 미해당: EXP-060 paired baseline |10s warmup + 30s|1 SKU; stock 100|-|no|Baseline from another session; CPU overcommit|
|[EXP-063-redis-gate-failopen-and-paired-rerun.md](EXP-063-redis-gate-failopen-and-paired-rerun.md)|2,000/s| VU 미해당: EXP-060 paired baseline |10s warmup + 30s|1 SKU; stock 100|-|no|n=1-4; fail-open cause unconfirmed|
|[EXP-064-location-fault-convergence.md](EXP-064-location-fault-convergence.md)|-| 12 threads |-|100 orders; stock 40/location|-|no|Memory-model storm; no wall-clock load|
|[EXP-065-claim-cancel-race.md](EXP-065-claim-cancel-race.md)|-| 12 threads |-|40 orders; 2 locations|-|no|Concurrency assertions only; no rate|
|[EXP-066-db-outage-convergence.md](EXP-066-db-outage-convergence.md)|-| 12 threads |-|80 orders; stock 40/location|-|no|n=1 per condition; state convergence|
|[EXP-067-event-consumer-contract.md](EXP-067-event-consumer-contract.md)|-| None |~9s|6 workflows|-|no|Deterministic contract test, no load|
|[EXP-068-stage-evidence-map.md](EXP-068-stage-evidence-map.md)|-| None |-|777 tests|-|no|Evidence mapping; no experiment executed|
|[EXP-069-ci-shard-imbalance.md](EXP-069-ci-shard-imbalance.md)|-| None |-|120 classes; 73 containers|-|no|CI timing analysis; no load run|
|[EXP-070-real-stack-fault-injection.md](EXP-070-real-stack-fault-injection.md)|40/s| 64 threads |14s|560 orders; stock 40/location|-|no|n=1 per fault; no resource limits|
|[EXP-071-production-like-fault-injection.md](EXP-071-production-like-fault-injection.md)|50/s| VU 미해당: harness not in repo |40s fault window|stock 1,000,000 per warehouse|-|no|n=1 scenarios; single host|
|[EXP-072-kafka-outage-relay.md](EXP-072-kafka-outage-relay.md)|30 reservations/s (~60 events/s)| VU 미해당: producer 1 |70s|2,100 reservations|-|no|n=1 per Kafka scenario|
|[EXP-073-paypal-sandbox-payouts-response-shapes.md](EXP-073-paypal-sandbox-payouts-response-shapes.md)|-| None |-|6 Sandbox payouts|-|no|Provider probe; no load or timing|
|[EXP-074-slow-test-forensics.md](EXP-074-slow-test-forensics.md)|-| None |-|115 test classes|-|no|Forensics; local timing, CI unverified|
|[EXP-075-ci-pipeline-reliability.md](EXP-075-ci-pipeline-reliability.md)|-| None |-|300 CI runs|-|no|CI log analysis, no load|
|[EXP-076-shard-balance.md](EXP-076-shard-balance.md)|-| None |-|111 runs; 142 classes|-|no|Simulation from CI data; no load|
|[EXP-077-payout-dispatch-provider-integration.md](EXP-077-payout-dispatch-provider-integration.md)|-| None |tests 3.5-7.7s|1 payout; 10,000 KRW|S0/P0|yes|Single fake-PayPal integration test|
|[EXP-078-relay-lease-length.md](EXP-078-relay-lease-length.md)|30 reservations/s| VU 미해당: producer 1 |70s|-|-|yes|n=2 per lease length|
|[EXP-079-expiry-sweep-bound.md](EXP-079-expiry-sweep-bound.md)|-| None |-|120,000 sweep rows|-|no|Single-session EXPLAIN; no concurrency|
|[EXP-080-seller-statement-index.md](EXP-080-seller-statement-index.md)|-| None |-|200 sellers; 400k captures; 150k journals|-|no|Single-session EXPLAIN; synthetic data|
|[EXP-081-paypal-double-vs-sandbox.md](EXP-081-paypal-double-vs-sandbox.md)|-| None |-|108 requests; 24 orders; 4 approved|-|no|Sandbox probe; no load|
|[EXP-082-event-consumer-contract.md](EXP-082-event-consumer-contract.md)|-| None |-|18/36 events per test|-|no|Deterministic tests; no load|
|[EXP-083-reorder-idempotency-retention.md](EXP-083-reorder-idempotency-retention.md)|-| None |-|1k-10M rows|-|no|Storage sizing; no load parameters|
|[EXP-084-test-redundancy-audit.md](EXP-084-test-redundancy-audit.md)|-| None |-|999 tests; 169 classes|-|no|Test audit; no experiment workload|
|[EXP-085-fault-injection-repeated.md](EXP-085-fault-injection-repeated.md)|40/s| 64 threads |14s per run; n=5|560 orders; stock 40/location|P2/S3|yes|Single host; nine conditions|
|[EXP-086-admission-k-ttl-and-authorize-window.md](EXP-086-admission-k-ttl-and-authorize-window.md)|-| None |100 cells; 15.2 min wall|K/TTL grid; synthetic buyers|-|yes|Virtual clock; not wall-clock load|
|[EXP-087-fault-injection-network-disk-multi-app.md](EXP-087-fault-injection-network-disk-multi-app.md)|40/s| 64 threads |-|560 orders; stock 40/location|-|no|n=5 per condition; single host|
|[EXP-088-paypal-definitive-rejection-and-authorization-expiry.md](EXP-088-paypal-definitive-rejection-and-authorization-expiry.md)|-| None |-|-|-|no|Mock PayPal; zero Sandbox calls|
|[EXP-089-kafka-outage-repeated.md](EXP-089-kafka-outage-repeated.md)|20 workflows/s (~40 events/s)| VU 미해당: producer 1, consumer group 1 |10s + outage + 20s|workflow v1/v2; 3 partitions|-|no|n=5; 10-minute outage excluded|
|[EXP-090-admission-lock-failure-and-tombstone-size.md](EXP-090-admission-lock-failure-and-tombstone-size.md)|-| 30 threads |12.8s|900 joins; 50k tickets|-|no|Shared-host lock probe; observed ~70/s|
|[EXP-091-kafka-first-delivery-order.md](EXP-091-kafka-first-delivery-order.md)|20 workflows/s| VU 미해당: producer 1, consumer group 1 |pause 20s|1,000 workflows/run; 2,000 events|-|no|R-condition matrix; no S/P profile|
|[EXP-092-admission-tombstone-purge-and-live-ticket.md](EXP-092-admission-tombstone-purge-and-live-ticket.md)|-| None |-|100k/1M/5M tickets|-|no|Synthetic SQL; no sustained load|
|[EXP-093-return-window-and-inspection-deadline.md](EXP-093-return-window-and-inspection-deadline.md)|-| None |-|-|-|no|Pre-registered; zero runs executed|
|[EXP-094-paypal-sandbox-rejection-rules-and-authorization-webhooks.md](EXP-094-paypal-sandbox-rejection-rules-and-authorization-webhooks.md)|-| None |68 min (07:06-08:14Z)|15 mutations; 8+ authorizations|-|no|Sandbox probe; no load|
|[EXP-095-fault-injection-deep-cells.md](EXP-095-fault-injection-deep-cells.md)|-| None |-|560 requests; stock 40/location|-|no|131 runs; inherits EXP-087 load model|
|[EXP-096-operator-identity-maker-checker.md](EXP-096-operator-identity-maker-checker.md)|-| None |-|1,048 tests|-|no|Security rule tests; no load|
|[EXP-097-ci-observation.md](EXP-097-ci-observation.md)|-| None |-|253 attempts; 239 runs|S0-S3|yes|S labels are CI time windows|
|[EXP-099-redis-admission-control-test-flake.md](EXP-099-redis-admission-control-test-flake.md)|-| None |-|250-400 per arm; 43 CI runs|-|no|Flake reproduction; no offered rate|
|[EXP-100-kafka-first-delivery-fix-real-stack.md](EXP-100-kafka-first-delivery-fix-real-stack.md)|20 workflows/s| VU 미해당: producer 1, consumer group 1 |50s trials; pause20|2,000 events/run; 2 locations|-|no|35 of 45 planned trials completed|
|[EXP-101-account-authentication-promise-matrix.md](EXP-101-account-authentication-promise-matrix.md)|-| None |-|-|-|no|No load, rate, VU, or duration; promise matrix|
|[EXP-102-payout-sandbox-e2e-and-q013-closure.md](EXP-102-payout-sandbox-e2e-and-q013-closure.md)|-| None |-|15 payouts, 3 runs|-|no|No rate/VU; sandbox E2E only|
|[EXP-103-balance-report-id-crosswalk-real-sandbox.md](EXP-103-balance-report-id-crosswalk-real-sandbox.md)|-| None |-|133 transactions; 39-row CSV|-|no|No rate/VU; ID crosswalk only|
|[EXP-104-fault-injection-closeout.md](EXP-104-fault-injection-closeout.md)|-| None |-|app 2, location 2, PostgreSQL 3|P2/S3|yes|Fault-injection closeout; no offered rate|
|[EXP-105-experiment-gap-closeout.md](EXP-105-experiment-gap-closeout.md)|-| None |-|-|-|no|Gap closeout only; no load test|
|[EXP-106-scheduler-hikari-pool-starvation.md](EXP-106-scheduler-hikari-pool-starvation.md)|20/60/200 req/s| VUS 300 / maxVUS 800 (open mode) |30s (10s warmup)|40,000 products, 80,000 SKU|-|no|Arrival-rate VUs not stated; 40 VU preliminary|
|[EXP-107-balance-report-import-scale.md](EXP-107-balance-report-import-scale.md)|-| None |-|10-9,999 rows|S4/P5|no|Import benchmark; computed 4,719 rows/s|
|[EXP-108-dependency-slowness-thread-saturation.md](EXP-108-dependency-slowness-thread-saturation.md)|catalog 20/s; webhook 1-8/s; location 10-40/s| max 1,500 |5s+25s+15s cells|2,000 products, 4,000 SKU|-|no|Per-cell arrival rates; no single dominant rate|
|[EXP-109-resilience-reapproach.md](EXP-109-resilience-reapproach.md)|location 20/s| VU 미해당: 1,498 Sandbox calls |-|1,498 Sandbox calls|-|no|No load run; real Sandbox calls only|
|[EXP-110-recovery-worker-pool-clean-rerun.md](EXP-110-recovery-worker-pool-clean-rerun.md)|60/200 req/s| VUS 300 / maxVUS 800 (open mode) |30s (10s warmup)|3,000 rows per job type|-|no|Arrival-rate VUs unstated|
|[EXP-111-ledger-integrity-durability.md](EXP-111-ledger-integrity-durability.md)|-| None |-|settlement journal/entry|-|no|No rate/VU; cost tests n=5-8|
|[EXP-112-queue-wakeup-lock-crossdb-alternatives.md](EXP-112-queue-wakeup-lock-crossdb-alternatives.md)|60/30/5/2 jobs/s| VU 미해당: queue job producer |10 min (60s warmup)|5 queues; 500k/250k/100k history|-|no|Queue job rates; no RPS/VU|
|[EXP-113-account-notification-delivery-and-audit-stream.md](EXP-113-account-notification-delivery-and-audit-stream.md)|0.116 TPS assumed| VU 미해당: signup counts |60s/120s windows|20/48 signups per arm|P2/S1|yes|Signup counts, not RPS|
|[EXP-114-seller-statement-projection-and-transition-signals.md](EXP-114-seller-statement-projection-and-transition-signals.md)|-| None |-|9.7M ledger entries|-|no|pgbench tps results; no offered rate|
|[EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md](EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md)|-| concurrency 8 |-|9.7M entries, 4 sellers|-|no|Concurrency only; no offered rate|
|[EXP-116-audit-table-append-only-guards.md](EXP-116-audit-table-append-only-guards.md)|-| pgbench c=1/8 |3s warm + 10s|16 audit tables|P2/S1|yes|Concurrency only; no offered rate|
|[EXP-117-distributed-upgrade-candidates-reproduction.md](EXP-117-distributed-upgrade-candidates-reproduction.md)|-| None |-|-|-|no|Reproduction judgment; no load run|
|[EXP-118-multi-instance-assumption-audit.md](EXP-118-multi-instance-assumption-audit.md)|200/s, 2,000/s| VU 미해당: 90 burst threads / 100 races |90s / 100s|stock 1,000|-|no|Two separate arms; VUs unstated|
|[EXP-119-paypal-request-id-retention.md](EXP-119-paypal-request-id-retention.md)|-| None |-|n=3 runs|-|no|Correctness runs; no rate|
|[EXP-120-shopping-assistant-search-and-tool-safety.md](EXP-120-shopping-assistant-search-and-tool-safety.md)|-| None |-|120 products, 64 queries|S0|no|Offline search evaluation; no load|
|[EXP-121-seller-return-refund-recommendation.md](EXP-121-seller-return-refund-recommendation.md)|-| None |-|60 labels|-|no|Offline rule evaluation; no load|
|[EXP-122-local-qwen-live-model-evaluation.md](EXP-122-local-qwen-live-model-evaluation.md)|-| None |-|20 injections, 17 tasks, 60 returns|-|no|Model eval; no load|
|[EXP-123-product-search-candidate-pruning-at-scale.md](EXP-123-product-search-candidate-pruning-at-scale.md)|-| None |-|10k/100k/300k products|-|no|Query latency benchmark; no offered rate|
|[EXP-124-assistant-reply-language-without-extra-generation.md](EXP-124-assistant-reply-language-without-extra-generation.md)|-| None |-|-|-|no|Model eval; no load|
|[EXP-125-assistant-korean-add-request-repair.md](EXP-125-assistant-korean-add-request-repair.md)|-| None |-|-|-|no|Model eval; no load|
|[EXP-126-product-search-common-gram-top-tier.md](EXP-126-product-search-common-gram-top-tier.md)|-| None |-|100k/300k products, 64 queries|-|no|SQL benchmark; no offered RPS|
|[EXP-127-multi-account-low-stock-hoarding-mitigations.md](EXP-127-multi-account-low-stock-hoarding-mitigations.md)|-| 4 hoarder + 4 buyer |780s|stock 5, SKU 1|-|no|Hold-time scenario; no RPS|
|[EXP-128-paypal-transaction-and-webhook-pull-reconciliation.md](EXP-128-paypal-transaction-and-webhook-pull-reconciliation.md)|20,000 captures/day| VU 미해당: 20,000 captures/day |-|-|-|yes|Daily assumption only; no load run|
|[EXP-129-payment-provider-phase-claim-multi-instance.md](EXP-129-payment-provider-phase-claim-multi-instance.md)|-| None |-|-|-|no|Correctness tests; no rate|
|[EXP-130-ops-resilience.md](EXP-130-ops-resilience.md)|60 req/min; 20 writes/s| VU 미해당: ops target |10 min|ledger 1,000 rows|-|no|Targets only; not production SLA|
|[EXP-131-hot-sku-order-coordinator-ceiling-baseline.md](EXP-131-hot-sku-order-coordinator-ceiling-baseline.md)|500/1000/2000 req/s| max 3,000 |20s|stock 100, SKU 1|-|no|2000/s arm aborted; only 500/1000|
|[EXP-132-two-jvm-payment-capture-remeasurement.md](EXP-132-two-jvm-payment-capture-remeasurement.md)|-| None |-|100 operations; SKU stock 120|-|no|100 operations per arm; no rate|
|[EXP-133-seller-ledger-lock-wait-before-after-v10.md](EXP-133-seller-ledger-lock-wait-before-after-v10.md)|-| W=4 writers |-|392,000 ledger entries|P5/S4|yes|Lock-wait microbenchmark; no offered rate|
|[EXP-134-kafka-consumer-crash-duplicate-effect.md](EXP-134-kafka-consumer-crash-duplicate-effect.md)|-| None |-|20 events, K=5|-|yes|Event count only; no rate|
|[EXP-135-product-search-http-mixed-load.md](EXP-135-product-search-http-mixed-load.md)|25 rps search; 25 writes/s| SEARCH_VUS 8 / max 24 |8s warm + 30s|100k products + 120|P2/S2|yes|VUs unstated; single run|
|[EXP-136-payment-failover-buyer-db-stop.md](EXP-136-payment-failover-buyer-db-stop.md)|-| None |63s|1 order, SKU 1|-|no|Single arm; no sustained load|
|[EXP-137-statement-parallel-query-vs-writes.md](EXP-137-statement-parallel-query-vs-writes.md)|-| 4 readers + 4 writers |2s ramp + 10s|5.3M entries|-|yes|Concurrency arms; no offered rate|
|[EXP-138-hot-sku-admission-queue-and-waiting-ux.md](EXP-138-hot-sku-admission-queue-and-waiting-ux.md)|2,000 checkout/s assumed; 200 concurrent| 200 |-|stock 100, K=10|-|no|200 concurrent; 2,000/s only assumed|
|[EXP-139-flash-sale-catalog-read-path.md](EXP-139-flash-sale-catalog-read-path.md)|1,000 rps| VUS 1,000 |60s|100k products, 200k SKU|-|no|k6 VUs unstated|
|[EXP-140-pgvector-semantic-search-cost-without-embedding-provider.md](EXP-140-pgvector-semantic-search-cost-without-embedding-provider.md)|300 search/s assumed| VU 미해당: assumed 300/s, no load |-|100,120 products|-|yes|Assumed load; no load run|
|[EXP-141-hot-sku-bucket-split.md](EXP-141-hot-sku-bucket-split.md)|2,000 req/s| max 3,000 |60s|stock 1,000|P2/S3|yes|All four criteria missed|
|[EXP-142-seller-balance-checkpoint-long-transaction-stall.md](EXP-142-seller-balance-checkpoint-long-transaction-stall.md)|10 tx/s| VU 미해당: 3 SQL sessions |60s/120s stall|100,000 entries|-|yes|Synthetic stall test|
|[EXP-143-kafka-real-mode-repro.md](EXP-143-kafka-real-mode-repro.md)|20 workflows/s| VU 미해당: relay producer |-|2,000 events per trial|-|no|No load duration/warmup stated|
|[EXP-144-exp-115-ledger-driver-rewrite-and-392k-direction.md](EXP-144-exp-115-ledger-driver-rewrite-and-392k-direction.md)|-| None |-|392,000 / 4,392,000 entries|P5/S4|yes|RPS not applicable; driver rewrite|
|[EXP-145-hot-sku-precheck-2000-baseline.md](EXP-145-hot-sku-precheck-2000-baseline.md)|2,000 req/s| max 3,000 |60s|stock 1,000|P2/S3|yes|Nearest arm 1,890.5/s, below target|
|[EXP-146-two-instance-chaos-slo-matrix.md](EXP-146-two-instance-chaos-slo-matrix.md)|2/s| 8 |120s control; 60-150s fault|-|-|no|Fault runs contaminated load1 >12|
|[EXP-147-outbox-bloat-retention-60m.md](EXP-147-outbox-bloat-retention-60m.md)|1,000 writes/s| VU 미해당: psql writer 1 session |60 min|200,000 accounts|-|no|Single 60-min run|
|[EXP-148-hot-sku-cpu-profile.md](EXP-148-hot-sku-cpu-profile.md)|2,000 req/s| 40 threads |60s|stock 1,000|-|no|VU counts unstated; generator arms excluded|
|[EXP-149-status-polling-and-observability-overhead.md](EXP-149-status-polling-and-observability-overhead.md)|2,000 req/s| MAX_VUS 6000 |60s|stock 1,000|P2/S3|yes|Targets unmet; 1,715.4/s max|
|[EXP-150-hot-sku-polling-k6-memory.md](EXP-150-hot-sku-polling-k6-memory.md)|2,000 req/s| MAX_VUS 6,000 |60s|stock 1,000|-|no|Completion unmet at 1,815.6/s|
|[EXP-151-hot-sku-2k-5s-polling-gui.md](EXP-151-hot-sku-2k-5s-polling-gui.md)|2,000 req/s| preAllocatedVUs 300; maxVUs 6000 |60s|stock 1,000|-|no|Single clean run; VUs tuned|
|[EXP-152-hot-sku-resource-webhook-batch.md](EXP-152-hot-sku-resource-webhook-batch.md)|2,000 req/s| preAllocatedVUs 600 |60s|stock 1,000|-|no|Single clean run; resource sizing|
|[EXP-153-webhook-delivery-and-batch-2-instance.md](EXP-153-webhook-delivery-and-batch-2-instance.md)|2,000/s; up to 2,600/s| preAllocatedVUs 600 |10s warm + 60s|stock 1,000|-|no|Delivery p95 50.58s with one worker|
|[EXP-154-webhook-jitter-and-retry-budget.md](EXP-154-webhook-jitter-and-retry-budget.md)|2,000 req/s| preAllocated 300 / max 3,000 (hot-sku default) |10s warm + 60s|stock 1,000|-|no|Claim size and jitter not separated|
|[EXP-155-kafka-pause20-before-after.md](EXP-155-kafka-pause20-before-after.md)|20 workflows/s| VU 미해당: 20 workflows/s producer |50s|2,000 events per run|-|yes|Sequential blocks; host load differs|
|[EXP-156-hot-sku-multi-sku-gate.md](EXP-156-hot-sku-multi-sku-gate.md)|2,000/s| max 3,000/6,000 |60s|SKU 10; stock 1,000|S3/P2|yes|VU sensitivity arm; n=1|
|[EXP-157-hot-sku-multi-sku-jfr.md](EXP-157-hot-sku-multi-sku-jfr.md)|2,000/s| max 3,000 |60s|SKU 10; stock 1,000|S3/P2|yes|JFR overhead; performance arm excluded|
|[EXP-158-authn-authorization-observation-ab.md](EXP-158-authn-authorization-observation-ab.md)|2,000/s| max 3,000 |60s|SKU 10; stock 1,000|S3/P2|yes|clean pair; p95 first pair not reproduced|
|[EXP-158-prioritized-load-shedding.md](EXP-158-prioritized-load-shedding.md)|critical 4 VU; low 20 VU| 4/20 |10s|app 1; PG 1|S3/P1|no|10s; host load 12.70|
|[EXP-159-openai-multi-provider-smoke.md](EXP-159-openai-multi-provider-smoke.md)|-| None |2 calls|OpenAI; unreachable provider|S0/P0|no|provider smoke; no load|
|[EXP-159-two-replica-global-load-shedding.md](EXP-159-two-replica-global-load-shedding.md)|-| critical 12; low 1 |15s|app 2; Redis 1; PG 1|S3/P2|no|lease TTL not tested|
|[EXP-160-location-cell-isolation.md](EXP-160-location-cell-isolation.md)|20 req/s| VU 미해당: 64 client threads |20s|cell 2; PG 2|S2/P2|no|circuit skip unconfirmed|
|[EXP-161-catalog-search-redis-cache.md](EXP-161-catalog-search-redis-cache.md)|30/s| 24 |30s|200 seller × 500 product|S1/P2|yes|TTL 60s experiment|
|[EXP-161-kafka-ha-broker-failure.md](EXP-161-kafka-ha-broker-failure.md)|-| 1 producer event |-|Kafka 3 broker; RF 3|S0/P0|no|app load 0|
|[EXP-162-capacity-model-validation.md](EXP-162-capacity-model-validation.md)|30/s model| VU 미해당: model only |-|existing EXP values|S1/P2|yes|new load 0|
|[EXP-162-redis-sentinel-failover.md](EXP-162-redis-sentinel-failover.md)|-| None |-|Redis 1+1; Sentinel 3|S0/P0|no|app e2e 0|
|[EXP-163-redis-sentinel-app-failover.md](EXP-163-redis-sentinel-app-failover.md)|100/s| max 500 |60s|app 1; Redis 3+2|S3/P2|no|app 1; n=1|
|[EXP-164-hot-path-jfr-flamegraph.md](EXP-164-hot-path-jfr-flamegraph.md)|300/s| max 500 |60s|app 1; PG 1; location 1|S3/P2|no|PENDING 8,434|
|[EXP-165-catalog-cache-singleflight.md](EXP-165-catalog-cache-singleflight.md)|30/s| 24 |30s|200 seller × 500 product|S1/P2|yes|lock TTL 2s; loader 11s|

## 집계

|항목|값|
|---|---:|
|실험 파일|156|
|rate 미기록|92|
|VU/thread 미기록|105|
|가정/공식 절 0건|92|
|rate 있음/VU 0건|33|
|rate/VU 모두 0건|72|

### rate는 있으나 VU가 없는 문서

|파일|rate|gap|
|---|---|---|
|[EXP-027-k6-current-auth-and-paypal-order-smoke.md](EXP-027-k6-current-auth-and-paypal-order-smoke.md)|1 session/s| 1 (single session) |
|[EXP-032-application-infrastructure-cache-readiness.md](EXP-032-application-infrastructure-cache-readiness.md)|2.78 sessions/s| VU 미해당: reuses EXP-016 |
|[EXP-034-sre-reliability-validation-plan.md](EXP-034-sre-reliability-validation-plan.md)|2.78 sessions/s| VU 미해당: plan only |
|[EXP-035-single-node-limit-and-horizontal-scaling.md](EXP-035-single-node-limit-and-horizontal-scaling.md)|5/10/20 it/s (30/60/120 HTTP RPS)| 48→192 |
|[EXP-051-login-herd-connection-nesting.md](EXP-051-login-herd-connection-nesting.md)|25/40/50/100/200/300 req/s| preAllocated 100 / max 3,000 |
|[EXP-061-event-log-fanout-and-replay.md](EXP-061-event-log-fanout-and-replay.md)|500-10,000 writes/s| VU 미해당: writer 4 connections, consumer 3-12 |
|[EXP-062-admission-gate-paired-comparison.md](EXP-062-admission-gate-paired-comparison.md)|1,000 and 2,000 orders/s| VU 미해당: EXP-060 paired baseline |
|[EXP-063-redis-gate-failopen-and-paired-rerun.md](EXP-063-redis-gate-failopen-and-paired-rerun.md)|2,000/s| VU 미해당: EXP-060 paired baseline |
|[EXP-071-production-like-fault-injection.md](EXP-071-production-like-fault-injection.md)|50/s| VU 미해당: harness not in repo |
|[EXP-072-kafka-outage-relay.md](EXP-072-kafka-outage-relay.md)|30 reservations/s (~60 events/s)| VU 미해당: producer 1 |
|[EXP-078-relay-lease-length.md](EXP-078-relay-lease-length.md)|30 reservations/s| VU 미해당: producer 1 |
|[EXP-087-fault-injection-network-disk-multi-app.md](EXP-087-fault-injection-network-disk-multi-app.md)|40/s| 64 threads |
|[EXP-089-kafka-outage-repeated.md](EXP-089-kafka-outage-repeated.md)|20 workflows/s (~40 events/s)| VU 미해당: producer 1, consumer group 1 |
|[EXP-091-kafka-first-delivery-order.md](EXP-091-kafka-first-delivery-order.md)|20 workflows/s| VU 미해당: producer 1, consumer group 1 |
|[EXP-100-kafka-first-delivery-fix-real-stack.md](EXP-100-kafka-first-delivery-fix-real-stack.md)|20 workflows/s| VU 미해당: producer 1, consumer group 1 |
|[EXP-109-resilience-reapproach.md](EXP-109-resilience-reapproach.md)|location 20/s| VU 미해당: 1,498 Sandbox calls |
|[EXP-110-recovery-worker-pool-clean-rerun.md](EXP-110-recovery-worker-pool-clean-rerun.md)|60/200 req/s| VUS 300 / maxVUS 800 (open mode) |
|[EXP-112-queue-wakeup-lock-crossdb-alternatives.md](EXP-112-queue-wakeup-lock-crossdb-alternatives.md)|60/30/5/2 jobs/s| VU 미해당: queue job producer |
|[EXP-113-account-notification-delivery-and-audit-stream.md](EXP-113-account-notification-delivery-and-audit-stream.md)|0.116 TPS assumed| VU 미해당: signup counts |
|[EXP-118-multi-instance-assumption-audit.md](EXP-118-multi-instance-assumption-audit.md)|200/s, 2,000/s| VU 미해당: 90 burst threads / 100 races |
|[EXP-128-paypal-transaction-and-webhook-pull-reconciliation.md](EXP-128-paypal-transaction-and-webhook-pull-reconciliation.md)|20,000 captures/day| VU 미해당: 20,000 captures/day |
|[EXP-130-ops-resilience.md](EXP-130-ops-resilience.md)|60 req/min; 20 writes/s| VU 미해당: ops target |
|[EXP-135-product-search-http-mixed-load.md](EXP-135-product-search-http-mixed-load.md)|25 rps search; 25 writes/s| SEARCH_VUS 8 / max 24 |
|[EXP-139-flash-sale-catalog-read-path.md](EXP-139-flash-sale-catalog-read-path.md)|1,000 rps| VUS 1,000 |
|[EXP-140-pgvector-semantic-search-cost-without-embedding-provider.md](EXP-140-pgvector-semantic-search-cost-without-embedding-provider.md)|300 search/s assumed| VU 미해당: assumed 300/s, no load |
|[EXP-142-seller-balance-checkpoint-long-transaction-stall.md](EXP-142-seller-balance-checkpoint-long-transaction-stall.md)|10 tx/s| VU 미해당: 3 SQL sessions |
|[EXP-143-kafka-real-mode-repro.md](EXP-143-kafka-real-mode-repro.md)|20 workflows/s| VU 미해당: relay producer |
|[EXP-147-outbox-bloat-retention-60m.md](EXP-147-outbox-bloat-retention-60m.md)|1,000 writes/s| VU 미해당: psql writer 1 session |
|[EXP-148-hot-sku-cpu-profile.md](EXP-148-hot-sku-cpu-profile.md)|2,000 req/s| 40 threads |
|[EXP-154-webhook-jitter-and-retry-budget.md](EXP-154-webhook-jitter-and-retry-budget.md)|2,000 req/s| preAllocated 300 / max 3,000 (hot-sku default) |
|[EXP-155-kafka-pause20-before-after.md](EXP-155-kafka-pause20-before-after.md)|20 workflows/s| VU 미해당: 20 workflows/s producer |
|[EXP-160-location-cell-isolation.md](EXP-160-location-cell-isolation.md)|20 req/s| VU 미해당: 64 client threads |
|[EXP-162-capacity-model-validation.md](EXP-162-capacity-model-validation.md)|30/s model| VU 미해당: model only |

### rate와 VU가 모두 없는 문서

- 위 문서는 기능/장애/CI/모델 평가가 다수; `S0/P0`와 `용량 주장 미해당`을 본문에 명시
- 부하 실험인데 두 값이 모두 없으면 표의 gap을 다음 재측정 우선순위로 등록

## VU 산식

```text
L               = rate × p95_s
preAllocatedVUs = max(1, ceil(L × 1.2))
maxVUs          = max(preAllocatedVUs, ceil(rate × p99_s))
per_generator   = ceil(rate / generators)
polling_vus     = ceil(admitted × poll_interval_s / generators) + 100
```

- `L`은 Little's law 동시 처리 수; p50이 아니라 p95/p99를 사용
- `preAllocatedVUs`는 시작 시 미리 만드는 VU; 부족하면 k6가 `maxVUs`까지 증가
- generator가 N대면 k6의 rate는 전체 rate이고, 각 generator는 `rate/N`을 담당
- polling VU는 admitted 수와 poll 간격으로 정; submit VU와 같은 값으로 0건
- 문서에 VU만 있고 산식이 없으면 `측정 VU`이며 `산식 VU`가 미해당; 표에서 구분
- 실제 예: EXP-151 `preAllocatedVUs=300`, `maxVUs=6000`; EXP-152/153 `preAllocatedVUs=600`; EXP-060/145/149 `maxVUs=3000`

## VU 계산 예

|문서|rate|p95|`L=rate×p95`|실제 VU|해석|
|---|---:|---:|---:|---:|---|
|EXP-161 cache|30/s|16.3ms|0.49|24|broad miss 11s를 흡수하려고 VU 여유를 크게 둠|
|EXP-164 JFR|300/s|5.2ms|1.56|max 500|k6 1 generator, VU 여유 큼|
|EXP-153 webhook|2,600/s|836.5ms|2,174.9|preAllocatedVUs 600|pre VU < L; k6 maxVUs가 tail을 보충|
|EXP-065 claim race|0|0|0|12 threads|rate 실험이 아니라 동시성 test|
|EXP-159 global|12 critical VU|0|0|12|VU가 offered이고 rate는 별도|

- `L`이 실제 VU보다 크면 drop 또는 `maxVUs` 증가가 필요; EXP-153의 preAllocatedVUs 600은 L 2,174.9보다 미만
- `L`이 실제 VU보다 훨씬 작으면 VU 여유가 tail/cold miss를 흡수; EXP-161의 24 VU가 그 예
- `rate=0`은 기능·장애 test; VU/thread는 동시 호출 수이지 offered RPS가 미해당
- `VU=offered`인 closed model과 `rate`가 있는 open model을 같은 표에서 비교 0건
- p95가 없는 문서는 `L`을 계산 0건; p50으로 대체 0건

## 누락 해석

- rate만 있고 VU가 없는 문서는 k6가 `maxVUs`까지 VU를 늘리거나 `dropped_iterations`를 기록; 재현 시 VU를 명시
- VU만 있고 rate가 없는 문서는 closed model; `rate = VU / p95`로 역산하지 0건
- `threads`, `workers`, `concurrency`는 VU와 같은 뜻이 미해당; harness 구현을 확인
- `sessions/s`는 HTTP request/s가 미해당; 세션당 요청 수를 곱해야 함
- `offered`와 `completed`가 같은 열에 있으면 capacity 비교가 미해당

## RPS·TPS 변환

|원 단위|변환|예|주의|
|---|---|---|---|
|`sessions/s`|`HTTP RPS = sessions/s × requests/session`|EXP-016 2.78 session/s, 14 checkout|세션당 요청 수 선계산|
|`workflow/s`|`event/s = workflow/s × events/workflow`|EXP-089 20 workflow/s, ~40 event/s|event fanout 별도|
|`order/s`|`item write/s = order/s × lines/order`|hot SKU 1 line|lock 범위는 line 수|
|`it/s`|`HTTP RPS = it/s × requests/iteration`|EXP-035 20 it/s, 6 requests|iteration 정의 확인|
|`VU`|`offered = VU / p95` (closed)|12 critical VU|open model과 혼용 금지|
|`threads`|동시 호출 수|EXP-070 64 threads|VU와 동일하지 0건|

- `sessions/s`를 그대로 `rps` 열에 넣지 않는; 요청 수를 곱한 값과 원 세션 rate를 함께 기록
- `TPS`는 commit 단위; 한 주문이 여러 item/ledger row를 써도 TPS는 주문 또는 commit 정의를 기준
- `offered`와 `completed`를 같은 열에 넣으면 drop이 숨김; 두 열을 분리

## VU 상한과 drop

- `preAllocatedVUs`가 `L`보다 작으면 k6가 `maxVUs`까지 증가; `maxVUs`도 `L`보다 작으면 `dropped_iterations`가 난
- drop은 server error가 미해당; capacity 판정에서 `drop_ratio`를 따로 본
- `maxVUs`를 늘려도 p95가 SLO를 넘으면 capacity가 미해당; VU만 늘리는 것은 해결이 미해당
- generator가 2대면 한 generator의 VU 상한과 전체 rate를 혼동 0건
- polling VU와 submit VU를 같은 `MAX_VUS`로 묶으면 polling이 submit을 굶김

## 재현 체크

- [ ] `RATE`, `DURATION`, `GENERATORS`, `PRE_VUS`, `MAX_VUS`를 명시
- [ ] `executor`와 `timeUnit`을 명시
- [ ] session/s, workflow/s, order/s를 HTTP RPS 또는 event/s로 변환
- [ ] dataset row, stock, SKU 수를 명시
- [ ] warmup 시간과 cache TTL을 명시
- [ ] drop과 error를 분리
- [ ] p95 계산 창과 Prometheus scrape 간격을 명시
- [ ] 같은 조건 반복 수와 host load를 명시

## 문서별 적용 예

| 문서 | 원문 표기 | 정규화 | 다음 확인 |
|---|---|---|---|
| EXP-033 | 2.78/11.12/44.48 sessions/s | HTTP RPS = sessions × 6 | 세션당 요청 수 |
| EXP-035 | 20 it/s | 120 HTTP RPS | iteration 6 requests |
| EXP-053 | 1,000 reservations/s | location command/s | VU max 1,000 |
| EXP-060 | 2,000 orders/s | 2,000 submit/s | maxVUs 3,000 |
| EXP-089 | 20 workflows/s | ~40 events/s | fanout 2 |
| EXP-149 | 2,000/s | 202 poll + submit | MAX_VUS 6,000 |
| EXP-153 | 2,600/s | submit + delivery 별도 | preAllocatedVUs 600 |
| EXP-161 | 30/s | 30 HTTP search/s | VU 24 |

## 미측정 목록

- `rate`는 있지만 p95가 없어 `L`을 계산하지 못한 문서
- `VU`는 있지만 offered rate가 없어 capacity로 환산하지 못한 문서
- `sessions/s`, `workflows/s`, `it/s`를 HTTP RPS로 바꾸는 요청 수가 없는 문서
- generator 수와 `preAllocatedVUs`/`maxVUs`가 없는 k6 run
- Kafka producer/consumer VU, partition 수, event bytes가 없는 run
- Redis failover 구간의 gate VU와 retry queue가 없는 run
- PayPal sandbox latency 분포와 p95가 없는 run
- host load, 다른 stack, image digest가 없는 run

## 용어

| 용어 | 정의 |
|---|---|
| offered | client가 보내려 한 요청 수 |
| completed | server가 응답을 끝낸 요청 수 |
| dropped | k6가 VU 부족으로 보내지 못한 iteration |
| shed | server가 503으로 거절한 요청 |
| VU | virtual user. open/closed model에서 의미 상이 |
| preAllocatedVUs | 시작 시 미리 만든 VU |
| maxVUs | k6가 늘릴 수 있는 VU 상한 |
| generator | k6 instance. 전체 rate 분담 |
| p95 | 95 percentile 응답 시간. 같은 arm/창에서만 비교 |

## 수집 범위

| 항목 | 포함 | 제외 |
|---|---|---|
| 실험 | `docs/03-experiments/EXP-*.md` 156개 | 하위 디렉터리 raw·evidence |
| 수치 | 본문에 문자열로 적힌 rate/VU/duration/dataset | 코드·로그에서만 있는 값 |
| 시나리오 | 본문의 S/P 표기 | capacity register에만 있는 값 |
| 가정 | `가정/공식/트래픽/용량` heading | 각주·링크 안 설명 |
| 판정 | 각 EXP의 결론 | 이 표의 자동 해석 |

- 원본 JSONL은 감사 시점 스냅샷; 문서 수정 뒤 `traffic-inventory_check.py`로 링크와 행 수 검사
- 자동 추출 rate는 offered/completed 구분 0건; 인용 시 원문 확인
- `-`는 0 미해당; 미기록을 0으로 바꾸면 평균·합계 오류
- 이 표는 새 부하 실행 0건; 다음 실험 가정 입력
- 모든 EXP 상단 `트래픽 인벤토리` 줄의 복귀 지점
- 수치 변경 시 JSONL과 표를 같은 PR에서 수정
- 표의 gap은 삭제 0건; 재측정 뒤에만 gap 감소
- rate와 VU가 모두 있는 행도 p95가 없으면 capacity 미해당
- S/P가 `-`인 행은 프로필 미정; 용량 주장 사용 0건
- 새 EXP는 JSONL 행과 표 row를 먼저 추가
- 문서 링크 검사는 `traffic-inventory_check.py` 소유
- 표의 숫자는 원문 인용; 반올림 0건
- 인벤토리 표 버전은 2026-12-08 감사 스냅샷
