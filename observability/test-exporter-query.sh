#!/usr/bin/env bash
# postgres-exporter의 사용자 쿼리 지표 이름을 실제 컨테이너에서 확인한다.
# 저장소가 Docker 공유 경로 밖일 수 있으므로 쿼리 파일은 컨테이너로 직접 복사한다.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
tag="ops-resilience-query-$$"
network="${tag}"
postgres="${tag}-postgres"
exporter="${tag}-exporter"

cleanup() {
    docker rm -f "${exporter}" "${postgres}" >/dev/null 2>&1 || true
    docker network rm "${network}" >/dev/null 2>&1 || true
}
trap cleanup EXIT

docker network create --label atlasexp=ops-resilience-query-test "${network}" >/dev/null
docker run -d \
    --name "${postgres}" \
    --label atlasexp=ops-resilience-query-test \
    --network "${network}" \
    --env POSTGRES_PASSWORD=local-test-only \
    --env POSTGRES_HOST_AUTH_METHOD=trust \
    postgres:18.6 >/dev/null

ready=0
for _ in $(seq 1 60); do
    if docker exec "${postgres}" pg_isready -U postgres -d postgres >/dev/null 2>&1; then
        ready=1
        break
    fi
    sleep 1
done
if [[ "${ready}" != 1 ]]; then
    echo "temporary PostgreSQL did not become ready" >&2
    exit 1
fi

docker create \
    --name "${exporter}" \
    --label atlasexp=ops-resilience-query-test \
    --network "${network}" \
    --env "DATA_SOURCE_URI=${postgres}:5432/postgres?sslmode=disable" \
    --env DATA_SOURCE_USER=postgres \
    --env DATA_SOURCE_PASS=local-test-only \
    --entrypoint sh \
    prometheuscommunity/postgres-exporter:v0.17.1 \
    -c 'exec postgres_exporter --extend.query-path=/queries.yml' >/dev/null
docker cp "${repo_root}/observability/postgres-exporter-queries.yml" \
    "${exporter}:/queries.yml" >/dev/null
docker start "${exporter}" >/dev/null

metrics="$(mktemp)"
for _ in $(seq 1 30); do
    if docker exec "${exporter}" wget -qO- http://127.0.0.1:9187/metrics > "${metrics}" 2>/dev/null; then
        break
    fi
    sleep 1
done

fail=0
for expected in \
    '^sync_replication_configured(\{[^}]*\})? 0([.]0+)?$' \
    '^sync_replication_synchronous_standby_count(\{[^}]*\})? 0([.]0+)?$' \
    '^sync_replication_max_replay_lag_bytes(\{[^}]*\})? 0([.]0+)?$'
do
    if grep -Eq "${expected}" "${metrics}"; then
        echo "ok ${expected}"
    else
        echo "missing metric matching ${expected}" >&2
        fail=1
    fi
done
rm -f "${metrics}"
exit "${fail}"
