-- 비동시 빌드는 SHARE 잠금으로 쓰기를 막지만 CONCURRENTLY 는 막지 않는다(EXP-187). Flyway 는 이 파일을 트랜잭션 밖에서 실행한다.
CREATE INDEX CONCURRENTLY IF NOT EXISTS concurrent_probe_a_idx ON concurrent_probe (a);
