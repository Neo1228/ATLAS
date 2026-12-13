# EXP-190(#1259) 후보 A 의 공정 대안 비교 함수. env.sh <tag>, run-lib.sh, rerun-lib.sh 다음에 source 한다.
#   source env.sh evb; source run-lib.sh; source rerun-lib.sh; source variants-lib.sh
# 후보(application 컨테이너를 환경 변수만 바꿔 다시 만든다. 같은 이미지, 같은 데이터, 같은 부하):
#   A   현행(변형 없음)            AS  단계 1 겹침 수 재계산 생략(EV_SQL_S1)      AP  검색 전용 풀 분리(같은 서버, EV_SRP_*)
#   APS AP + AS                    AR  streaming replica 로 검색(EV_SRP_URL=replica)   ARS AR + AS
#   C   OpenSearch C1 은 rerun-lib.sh 의 cand_up c / pair_run 을 그대로 쓴다.
# 원자료는 저장소 밖 $EVB_OUT 에 쌓는다(variants.tsv: 한 run 한 줄).

# replica 후보의 profile(cand-r)을 포함해 EVB_SC 를 다시 정의한다.
EVB_SC() { S compose "$EVB_TAG" --profile cand-b --profile cand-c --profile cand-r "$@"; }

SRP_PARAMS='ApplicationName=search-read&options=-c%20statement_timeout%3D30000'
PRIMARY_SRP_URL="jdbc:postgresql://postgres:5432/atlas?$SRP_PARAMS"
REPLICA_SRP_URL="jdbc:postgresql://postgres-replica:5432/atlas?$SRP_PARAMS"
APP_PORT="${EV_APP_PORT:-28180}"

# replica_init: primary 에 복제 접속(pg_hba)을 열고, 일회성 컨테이너가 pg_basebackup -R -C -S evb_replica 로 replica 데이터를 만든다.
# 데이터가 이미 있으면 건너뛴다. 시드와 hotset 이 끝난 뒤에 부른다(basebackup 에 데이터가 들어간다).
replica_init() {
  S compose "$EVB_TAG" exec -T postgres sh -c 'grep -q "^host replication" "$PGDATA/pg_hba.conf" || echo "host replication all all scram-sha-256" >> "$PGDATA/pg_hba.conf"' || return 1
  sq "SELECT pg_reload_conf()" >/dev/null
  S compose "$EVB_TAG" --profile cand-r-init run --rm --no-deps postgres-replica-init || return 1
  echo "REPLICA_SLOT $(sq "SELECT slot_name || ' ' || active FROM pg_replication_slots")"
}

# replica_caught_up [timeout_s]: primary 의 pg_stat_replication 에서 sent_lsn 과 replay_lsn 의 차이가 0 이 될 때까지 기다린다(출력: 걸린 초).
replica_caught_up() {
  local to="${1:-180}" t0 d; t0=$(date +%s)
  while :; do
    d="$(sq "SELECT COALESCE(max(pg_wal_lsn_diff(pg_current_wal_lsn(), replay_lsn)), -1)::bigint FROM pg_stat_replication" 2>/dev/null)"
    [[ "$d" == 0 ]] && { echo $(( $(date +%s) - t0 )); return 0; }
    (( $(date +%s) - t0 < to )) || { echo "TIMEOUT(diff=$d)"; return 1; }
    sleep 2
  done
}
replica_up() { EVB_SC up -d --wait postgres-replica >/dev/null 2>&1 || { echo "replica_up: 기동 실패"; return 1; }; echo "REPLICA_UP catchup_s=$(replica_caught_up)"; }
replica_down() { EVB_SC stop postgres-replica >/dev/null 2>&1; }
rq() { S compose "$EVB_TAG" exec -T postgres-replica psql -XAt -U atlas -d atlas -c "$1"; }   # replica 한 줄 질의

# repl_sample <label> <seconds>: primary 의 pg_stat_replication 을 2초마다 남긴다(epoch_ms, write_lag, flush_lag, replay_lag 초, 미반영 WAL 바이트). 백그라운드용.
repl_sample() {
  local label="$1" end=$((SECONDS+$2)); : > "$EVB_OUT/$label.repl"
  while (( SECONDS < end )); do
    echo "$(now_ms)|$(sq "SELECT COALESCE(extract(epoch FROM write_lag),0) || '|' || COALESCE(extract(epoch FROM flush_lag),0) || '|' || COALESCE(extract(epoch FROM replay_lag),0) || '|' || pg_wal_lsn_diff(pg_current_wal_lsn(), replay_lsn) FROM pg_stat_replication LIMIT 1" 2>/dev/null)" >> "$EVB_OUT/$label.repl"
    sleep 2
  done
}
# repl_summary <label>: replay_lag 초의 p99, 최대와 미반영 WAL 바이트 최대
repl_summary() {
  python3 - "$EVB_OUT/$1.repl" <<'PY'
import sys
lag, behind = [], 0
for line in open(sys.argv[1]):
    f = line.strip().split("|")
    if len(f) >= 5 and f[3] != "":
        lag.append(float(f[3])); behind = max(behind, float(f[4]))
lag.sort()
print("REPL none" if not lag else "REPL samples=%d replay_lag_p99_s=%.3f replay_lag_max_s=%.3f wal_behind_max_bytes=%d"
      % (len(lag), lag[min(len(lag) - 1, int(0.99 * (len(lag) - 1)) + 1)], lag[-1], behind))
PY
}
# conflicts: replica 의 질의 취소 누계(pg_stat_database_conflicts). 시리즈 전후로 부르고 차이를 본다.
replica_conflicts() { rq "SELECT confl_tablespace || ',' || confl_lock || ',' || confl_snapshot || ',' || confl_bufferpin || ',' || confl_deadlock FROM pg_stat_database_conflicts WHERE datname = 'atlas'"; }

# app_variant <A|AS|AP|APS|AR|ARS>: 후보 저장소 컨테이너를 멈추고(replica 는 AR* 일 때만 켬) application 을 변형 환경으로 다시 만든 뒤 워밍업한다.
app_variant() {
  local v="$1" i code
  export EV_SRP_ENABLED=false EV_SRP_URL= EV_SQL_S1=false
  case "$v" in
    A) ;;
    AS) EV_SQL_S1=true ;;
    AP) EV_SRP_ENABLED=true; EV_SRP_URL="$PRIMARY_SRP_URL" ;;
    APS) EV_SRP_ENABLED=true; EV_SRP_URL="$PRIMARY_SRP_URL"; EV_SQL_S1=true ;;
    AR) EV_SRP_ENABLED=true; EV_SRP_URL="$REPLICA_SRP_URL" ;;
    ARS) EV_SRP_ENABLED=true; EV_SRP_URL="$REPLICA_SRP_URL"; EV_SQL_S1=true ;;
    *) echo "app_variant: A|AS|AP|APS|AR|ARS"; return 2 ;;
  esac
  export EV_SRP_ENABLED EV_SRP_URL EV_SQL_S1
  cand_down all; EVB_CAND=none
  if [[ "$v" == AR* ]]; then replica_up || return 1; else replica_down; fi
  EVB_SC up -d --force-recreate --no-deps application >/dev/null 2>&1 || { echo "app_variant $v: application 기동 실패"; return 1; }
  for i in $(seq 1 60); do
    code="$(curl -s -o /dev/null -m 3 -w '%{http_code}' "http://127.0.0.1:$APP_PORT/api/products/search?q=%EC%9A%B4%EB%8F%99%ED%99%94&limit=5")"
    [[ "$code" == 200 ]] && break; sleep 3
  done
  [[ "$code" == 200 ]] || { echo "app_variant $v: 검색 API 가 200 이 아님($code)"; return 1; }
  export EVB_VARIANT="$v"
  echo "APP_VARIANT $v srp=$EV_SRP_ENABLED s1=$EV_SQL_S1 image=$(S compose "$EVB_TAG" ps application --format '{{.Image}}')"
  warmup || return 1
  warm_pair application:8080 /api/products/search
}

# act_sample <label> <delay_s>: run 한가운데의 연결 수를 application_name 별로 남긴다(검색 풀이 따로 서는지 확인: search-read 연결이 보여야 함).
act_sample() {
  local label="$1"; sleep "$2"
  { echo "PRIMARY"; sq "SELECT name || ' ' || state || ' ' || n FROM (SELECT coalesce(nullif(application_name,''),'(none)') AS name, state, count(*) AS n FROM pg_stat_activity WHERE datname='atlas' AND backend_type='client backend' GROUP BY 1, 2) x ORDER BY 1" ;
    if [[ "${EVB_VARIANT:-}" == AR* ]]; then echo "REPLICA"; rq "SELECT name || ' ' || state || ' ' || n FROM (SELECT coalesce(nullif(application_name,''),'(none)') AS name, state, count(*) AS n FROM pg_stat_activity WHERE datname='atlas' AND backend_type='client backend' GROUP BY 1, 2) x ORDER BY 1"; fi; } > "$EVB_OUT/$label.act" 2>&1
}

# fresh_token: 쓰기 계정의 access token 을 run 직전에 받는다(검색이 앱을 포화시키면 쓰기 k6 의 setup 로그인이 실패한다).
fresh_token() {
  S k6 "$EVB_TAG" event-platform/b-catalog-read-model/k6/write.js -e MODE=token -e RUN_ID="$EVB_RUN_ID" 2>&1 | grep -o 'TOKEN [A-Za-z0-9._-]*' | head -1 | cut -d' ' -f2
}
# variant_pair <label> <host> <path> <search_rate> <search_dur> <write_rate> <write_dur>: pair_run 과 같되 쓰기 토큰을 미리 받아 넘긴다.
variant_pair() {
  local label="$1" host="$2" path="$3" srate="$4" sdur="$5" wrate="$6" wdur="$7" token
  token="$(fresh_token)"; [[ -n "$token" ]] || { echo "NO_TOKEN $label"; return 1; }
  mark "$label-start"
  write_run "$label" "$wrate" "$wdur" -e PREAUTH_TOKEN="$token" > /dev/null &
  local wpid=$!
  search_run "$label" "$host" "$srate" "$sdur" "$path"
  wait "$wpid"
  mark "$label-end"
  bash "$R/load-tests/event-platform/run-gate.sh" end "$EVB_TAG" "$label" | tee -a "$EVB_OUT/clean.tsv"
  echo "WRITE $label $(cat "$EVB_OUT/$label.write")"
}

# warm_pair: 변형 전환 직후의 쓰기 경로 JIT 와 검색 풀을 데우는 판정 제외 run(검색 100건/s와 쓰기 100건/s 20초).
warm_pair() {
  local host="${1:-application:8080}" path="${2:-/api/products/search}" token
  token="$(fresh_token)"; [[ -n "$token" ]] || return 1
  write_run "warm-$EVB_VARIANT" 100 20s -e PREAUTH_TOKEN="$token" > /dev/null &
  local wpid=$!
  search_run "warm-$EVB_VARIANT" "$host" 100 20s "$path" > /dev/null
  wait "$wpid"; echo "WARM_PAIR $EVB_VARIANT done"
}

# variant_run <variant> <n> [search_rate=100] [write_rate=100]: 검색(35초)과 쓰기(40초)를 동시에 내는 한 run. 변형은 app_variant 로 미리 올려 둔다.
# 게이트가 DIRTY 이면 DISCARD(반환 1). 결과는 $EVB_OUT/variants.tsv 에 한 줄(label, 검색 RESULT, 쓰기 RESULT).
variant_run() {
  local v="$1" n="$2" srate="${3:-100}" wrate="${4:-100}" label="v-$1-$2" sampler="" act host=application:8080 path=/api/products/search
  if [[ "$v" == C ]]; then   # 후보 C(C1 설정): application 은 변형 없음(A)으로 되돌리고 replica 를 내린 뒤 OpenSearch 와 indexer-os 를 올린다.
    if [[ "${EVB_VARIANT:-}" != C ]]; then app_variant A || return 1; replica_down; cand_up c || return 1; fi
    host=indexer-os:8080; path=/api/read-model/products/search; export EVB_VARIANT=C
  fi
  wait_clean "$label" 180 || { echo "DISCARD $label (dirty start)"; return 1; }
  if [[ "$v" == AR* ]]; then repl_sample "$label" 44 & sampler=$!; fi
  act_sample "$label" 20 & act=$!
  variant_pair "$label" "$host" "$path" "$srate" "${EVB_SDUR:-35s}" "$wrate" "${EVB_WDUR:-40s}"
  wait "$act" 2>/dev/null; [[ -n "$sampler" ]] && wait "$sampler" 2>/dev/null
  printf '%s\t%s\t%s\t%s\n' "$label" "$(cat "$EVB_OUT/$label.search" 2>/dev/null)" "$(cat "$EVB_OUT/$label.write" 2>/dev/null)" "$(grep -h "$label" "$EVB_OUT/clean.tsv" | tail -1)" >> "$EVB_OUT/variants.tsv"
  [[ "$v" == AR* ]] && repl_summary "$label" | tee -a "$EVB_OUT/variants.tsv"
  echo "ACT $label: $(tr '\n' ';' < "$EVB_OUT/$label.act")"
}

# variant_series <variant>: variant_run 을 연속 3회 CLEAN 으로 채운다. DISCARD 는 같은 번호를 다시 시도하고 최대 6번 시도한다.
variant_series() {
  local v="$1" n=1 tries=0
  while (( n <= 3 && tries < 6 )); do
    tries=$((tries+1))
    if variant_run "$v" "$n"; then n=$((n+1)); else sleep 30; fi
  done
  (( n > 3 )) || { echo "SERIES_INCOMPLETE $v done=$((n-1)) tries=$tries"; return 1; }
}

# write_only_series: 검색 0건/s, 쓰기 100건/s 40초 3회(후보 A 상태에서). 쓰기 p95 악화 10% 판정의 기준선.
write_only_series() {
  local n=1 tries=0 label token
  export EVB_VARIANT=A
  token="$(fresh_token)"; write_run "w0-warm-1" 100 40s -e PREAUTH_TOKEN="$token" > /dev/null   # 판정 제외: 쓰기 경로 JIT 워밍(규칙 밖 판단)
  token="$(fresh_token)"; write_run "w0-warm-2" 100 40s -e PREAUTH_TOKEN="$token" > /dev/null
  while (( n <= 3 && tries < 6 )); do
    tries=$((tries+1)); label="w0-$n"
    wait_clean "$label" 180 || { echo "DISCARD $label"; sleep 30; continue; }
    token="$(fresh_token)"; mark "$label-start"; write_run "$label" 100 40s -e PREAUTH_TOKEN="$token"; mark "$label-end"
    bash "$R/load-tests/event-platform/run-gate.sh" end "$EVB_TAG" "$label" | tee -a "$EVB_OUT/clean.tsv"
    printf '%s\t-\t%s\n' "$label" "$(cat "$EVB_OUT/$label.write")" >> "$EVB_OUT/variants.tsv"
    n=$((n+1))
  done
  (( n > 3 )) || { echo "SERIES_INCOMPLETE w0 done=$((n-1))"; return 1; }
}

# sql_bench: DB 단 비교(S, S1, K1000, K3000). 변형을 번갈아 5바퀴, 질의 64건 x 5 = 320 표본. EXPLAIN ANALYZE 실행 시간(앱, 네트워크 제외).
sql_bench() {
  local q="$HERE_B/queries.json" v r
  python3 "$HERE_B/sql-variants.py" gen "$q" > "$EVB_OUT/sql-variants.sql" || return 1
  S psql "$EVB_TAG" < "$R/load-tests/catalog-search/variants/bench.sql" >/dev/null || return 1
  S psql "$EVB_TAG" < "$EVB_OUT/sql-variants.sql" >/dev/null || return 1
  sq "DELETE FROM bench_result WHERE tag = 'b1259'" >/dev/null
  mark sqlbench-start
  for r in 1 2 3 4 5; do for v in S S1 K1000 K3000; do sq "SELECT bench_run('b1259', '$v', 1)" >/dev/null; done; done
  mark sqlbench-end
  { sq "SELECT 'R|' || variant || '|' || query_id || '|' || exec_ms || '|' || candidates FROM bench_result WHERE tag = 'b1259'";
    sq "SELECT 'T|' || variant || '|' || query_id || '|' || top::text FROM bench_top WHERE tag = 'b1259'"; } > "$EVB_OUT/sql-bench.rows"
  python3 "$HERE_B/sql-variants.py" report < "$EVB_OUT/sql-bench.rows" | tee "$EVB_OUT/sql-bench.report"
  sq "DROP TABLE bench_result, bench_top, bench_variant, bench_query" >/dev/null
  sq "DROP FUNCTION bench_run(text, text, int), bench_candidates(jsonb), bench_sql(text)" >/dev/null
}
