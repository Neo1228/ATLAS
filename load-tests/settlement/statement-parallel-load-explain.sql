-- EXP-137 계획 증거를 남긴다. 기본 설정과 이 트랜잭션만 병렬을 끈 설정을 같은 조건에서 돌린다.
-- usage: psql -v seller=<uuid> -v "from=<ts>" -v "to=<ts>" -f statement-parallel-load-explain.sql
\set ON_ERROR_STOP on

\echo '=== parallel=default'
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
\ir statement-parallel-load-queries.sql
COMMIT;

\echo '=== parallel=off'
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL max_parallel_workers_per_gather = 0;
\ir statement-parallel-load-queries.sql
COMMIT;
