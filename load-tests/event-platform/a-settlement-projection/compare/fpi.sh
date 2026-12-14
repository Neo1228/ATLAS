#!/usr/bin/env bash
# EXP-189 재이행 3차: A3 outbox 트리거의 WAL 증가(2.87배) 중 full-page image(FPI) 비중을 분리한다.
#   cause.sh 는 트리거 켜짐과 꺼짐을 같은 DB 에서 CHECKPOINT 없이 순서대로 재서, 먼저 돈 쪽이 체크포인트 뒤 첫 수정 FPI 를 혼자 치렀을 수 있었다.
#   이 스크립트는 run 마다 새 DB(템플릿 복사) + CHECKPOINT 직후에 시작하고, 같은 run 안에서 분개 3,000건 구간을 연속 3개(s1~s3) 재서
#   체크포인트 직후 구간(FPI 많음)과 그 뒤 구간(FPI 감소)을 같은 run 에서 비교한다.
#
#   fpi.sh <OUT>      compare/run.sh up 으로 만든 컨테이너(atlas-eva-cmp, 템플릿 tmpl)에서 실행. 잠금 구간에서만.
# 기록: $OUT/fpi.tsv 한 줄 = arm rep seg txns wal_records wal_fpi wal_bytes fpi_size combined_size(pg_walinspect). 원자료는 저장소 밖.
# knobs: REPS(3), SEGS(3), TXNS(3000, 구간당 capture 분개 수), ORDER("a0 a3 a3 a0 a0 a3" 교차), LOCK_TAG(eva)
source "$(dirname "${BASH_SOURCE[0]}")/../../../lib/atlas-local.sh"
set -euo pipefail
export DOCKER_HOST=${DOCKER_HOST:-unix://$HOME/.colima/default/docker.sock}
OUT=${1:-${OUT:-$ATLAS_LOCAL/out/eva/fpi}}
REPO=${REPO:-$(git rev-parse --show-toplevel)}
HERE=$REPO/load-tests/event-platform/a-settlement-projection/compare
GATE=$REPO/load-tests/event-platform/run-gate.sh
CONTAINER=${CONTAINER:-atlas-eva-cmp}
LOCK_TAG=${LOCK_TAG:-eva}
SEGS=${SEGS:-3}
TXNS=${TXNS:-3000}
ORDER=${ORDER:-"a0 a3 a3 a0 a0 a3"}
mkdir -p "$OUT"
P() { docker exec -i "$CONTAINER" psql -X -q -v ON_ERROR_STOP=1 -U postgres -d "$1" "${@:2}"; }
say() { echo "[$(date +%H:%M:%S)] $*"; }

P postgres -c "CREATE EXTENSION IF NOT EXISTS pg_walinspect" >/dev/null
docker cp "$HERE/write.sql" "$CONTAINER:/tmp/write.sql"
echo -e "arm\trep\tseg\ttxns\twal_records\twal_fpi\twal_bytes\tfpi_size\tcombined_size\tlsn_bytes" > "$OUT/fpi.tsv"
P postgres -tA -c "SHOW full_page_writes; SHOW wal_compression; SHOW checkpoint_timeout; SHOW shared_buffers; SELECT version()" > "$OUT/settings.txt"

declare -A rep_of=()
for arm in $ORDER; do
  rep=$(( ${rep_of[$arm]:-0} + 1 )); rep_of[$arm]=$rep
  db="fpi_${arm}_r${rep}"; tag="fpi_${arm}_r${rep}"
  say "arm=$arm rep=$rep"
  docker exec "$CONTAINER" psql -X -q -U postgres -c "CREATE DATABASE $db TEMPLATE tmpl STRATEGY file_copy" >/dev/null
  [ "$arm" = a3 ] && P "$db" -c "ALTER TABLE settlement_entry ENABLE TRIGGER settlement_entry_event_capture"
  P "$db" -c "VACUUM (ANALYZE)" >/dev/null
  gate_line=$(bash "$GATE" start eva-cmp "$tag" "$LOCK_TAG" "${GATE_WAIT_S:-120}") && gate=CLEAN || gate=DIRTY
  say "$gate_line"
  P postgres -c "CHECKPOINT" >/dev/null   # 각 run 시작 전: 모든 페이지의 다음 수정이 FPI 대상이 된다
  for seg in $(seq 1 "$SEGS"); do
    s0=$(P postgres -tA -F ' ' -c "SELECT wal_records, wal_fpi, wal_bytes, pg_current_wal_flush_lsn() FROM pg_stat_wal")
    docker exec "$CONTAINER" pgbench -n -U postgres -d "$db" -f /tmp/write.sql -c 1 -t "$TXNS" >/dev/null
    s1=$(P postgres -tA -F ' ' -c "SELECT wal_records, wal_fpi, wal_bytes, pg_current_wal_flush_lsn() FROM pg_stat_wal")
    read -r r0 f0 b0 l0 <<<"$s0"; read -r r1 f1 b1 l1 <<<"$s1"
    insp=$(P postgres -tA -F ' ' -c "SELECT COALESCE(sum(fpi_size),0), COALESCE(sum(combined_size),0) FROM pg_get_wal_stats('$l0', '$l1')" 2>/dev/null || echo "NA NA")
    lsn_b=$(P postgres -tA -c "SELECT pg_wal_lsn_diff('$l1', '$l0')")
    echo -e "$arm\t$rep\t$seg\t$TXNS\t$((r1-r0))\t$((f1-f0))\t$(( b1-b0 ))\t${insp% *}\t${insp#* }\t$lsn_b" >> "$OUT/fpi.tsv"
  done
  bash "$GATE" end eva-cmp "$tag" | head -1 >> "$OUT/gate.txt" || true
  echo "$tag gate=$gate $gate_line" >> "$OUT/gate.txt"
  docker exec "$CONTAINER" psql -X -q -U postgres -c "DROP DATABASE $db WITH (FORCE)" >/dev/null
done
say "done"; column -t "$OUT/fpi.tsv"
