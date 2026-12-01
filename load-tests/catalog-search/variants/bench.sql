-- 원본 이관(EXP-123·EXP-126), 이 PR에서 실행하지 않음.
-- EXP-123 측정 함수. 변형 SQL(:query 등 명명 매개변수)을 $1..$5로 바꿔 EXPLAIN (ANALYZE, BUFFERS)로 잰다.
CREATE TABLE IF NOT EXISTS bench_variant (variant text PRIMARY KEY, sql text NOT NULL);
CREATE TABLE IF NOT EXISTS bench_result (
    tag text, variant text, query_id int, run int, exec_ms double precision, plan_ms double precision,
    shared_hit bigint, shared_read bigint, candidates bigint
);
CREATE TABLE IF NOT EXISTS bench_top (tag text, variant text, query_id int, top text[], PRIMARY KEY (tag, variant, query_id));

CREATE OR REPLACE FUNCTION bench_sql(v text) RETURNS text LANGUAGE sql AS $$
    SELECT replace(replace(replace(replace(replace(sql, ':query', '$1'), ':minPriceWon', '$2'), ':maxPriceWon', '$3'),
                   ':asOf', '$4'), ':limit', '$5')
    FROM bench_variant WHERE variant = v
$$;

-- 후보 수: product를 읽은 노드가 힙에서 가져온 행 수(남긴 행 + 필터·재검사로 버린 행).
CREATE OR REPLACE FUNCTION bench_candidates(node jsonb) RETURNS bigint LANGUAGE plpgsql AS $$
DECLARE
    child jsonb;
    best bigint := 0;
BEGIN
    IF node->>'Relation Name' = 'product' THEN
        RETURN round((COALESCE((node->>'Actual Rows')::numeric, 0) + COALESCE((node->>'Rows Removed by Filter')::numeric, 0)
            + COALESCE((node->>'Rows Removed by Index Recheck')::numeric, 0)) * COALESCE((node->>'Actual Loops')::numeric, 1))::bigint;
    END IF;
    FOR child IN SELECT * FROM jsonb_array_elements(COALESCE(node->'Plans', '[]')) LOOP
        best := greatest(best, bench_candidates(child));
    END LOOP;
    RETURN best;
END $$;

CREATE OR REPLACE FUNCTION bench_run(tag_in text, v text, runs int) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    q record;
    s text := bench_sql(v);
    j jsonb;
    t text[];
    r int;
BEGIN
    FOR q IN SELECT query_id, query FROM bench_query ORDER BY query_id LOOP
        EXECUTE format('SELECT array_agg(right(CAST(product_id AS text), 12)) FROM (%s) x', s)
            INTO t USING q.query, NULL::bigint, NULL::bigint, now(), 5;
        INSERT INTO bench_top VALUES (tag_in, v, q.query_id, COALESCE(t, '{}'))
            ON CONFLICT (tag, variant, query_id) DO UPDATE SET top = EXCLUDED.top;
        FOR r IN 1..runs LOOP
            EXECUTE 'EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) ' || s
                INTO j USING q.query, NULL::bigint, NULL::bigint, now(), 5;
            INSERT INTO bench_result VALUES (tag_in, v, q.query_id, r, (j->0->>'Execution Time')::float8,
                (j->0->>'Planning Time')::float8, (j->0->'Plan'->>'Shared Hit Blocks')::bigint,
                (j->0->'Plan'->>'Shared Read Blocks')::bigint, bench_candidates(j->0->'Plan'));
        END LOOP;
    END LOOP;
END $$;
