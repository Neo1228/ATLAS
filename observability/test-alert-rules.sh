#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
tar -C "${repo_root}/observability" -cf - alerts.yml alerts.test.yml prometheus.yml \
  | docker run --rm -i \
      --entrypoint=sh \
      prom/prometheus:v3.5.0 \
      -c 'mkdir -p /prometheus/atlas-test /etc/prometheus && tar -xf - -C /prometheus/atlas-test && cp /prometheus/atlas-test/alerts.yml /etc/prometheus/alerts.yml && promtool check config /prometheus/atlas-test/prometheus.yml && promtool test rules /prometheus/atlas-test/alerts.test.yml'
