-- FlywayConcurrentMigrationIntegrationTest 전용: CONCURRENTLY 문장은 다른 문장과 같은 파일에 둘 수 없어 표 생성을 따로 둔다.
CREATE TABLE concurrent_probe (id integer PRIMARY KEY, a integer NOT NULL);
INSERT INTO concurrent_probe SELECT g, g FROM generate_series(1, 1000) g;
