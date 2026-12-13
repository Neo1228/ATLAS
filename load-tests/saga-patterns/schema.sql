-- EXP-183 하네스 스키마. 모든 database에 같은 superset을 만들고 서비스가 자기 table만 쓴다.
CREATE TABLE IF NOT EXISTS saga (
    id text PRIMARY KEY, state text NOT NULL, created_at double precision NOT NULL, terminal_at double precision,
    lease_until double precision NOT NULL DEFAULT 0, attempt int NOT NULL DEFAULT 0, last_cmd_at double precision);
CREATE INDEX IF NOT EXISTS saga_active ON saga (created_at) WHERE state NOT IN ('COMPLETED', 'COMPENSATED');
CREATE INDEX IF NOT EXISTS saga_new ON saga (created_at) WHERE state = 'NEW';
CREATE TABLE IF NOT EXISTS outbox (id bigserial PRIMARY KEY, topic text NOT NULL, key text NOT NULL, payload text NOT NULL,
    sent boolean NOT NULL DEFAULT false);
CREATE INDEX IF NOT EXISTS outbox_unsent ON outbox (id) WHERE NOT sent;
-- state: 기본 DONE(패턴 d 와 EXP-183). (c2)의 외부 호출 단계만 IN_PROGRESS 를 쓴다(#1259).
CREATE TABLE IF NOT EXISTS inbox (msg_id text PRIMARY KEY, state text NOT NULL DEFAULT 'DONE');
CREATE TABLE IF NOT EXISTS idempotency (key text PRIMARY KEY, result text NOT NULL);
CREATE TABLE IF NOT EXISTS reservation (saga_id text PRIMARY KEY, state text NOT NULL);
CREATE TABLE IF NOT EXISTS tombstone (saga_id text PRIMARY KEY);
CREATE TABLE IF NOT EXISTS stock (id int PRIMARY KEY, available bigint NOT NULL CHECK (available >= 0));
CREATE TABLE IF NOT EXISTS effect_log (id bigserial PRIMARY KEY, saga_id text NOT NULL, kind text NOT NULL);
CREATE TABLE IF NOT EXISTS provider_capture (idem_key text PRIMARY KEY, result text NOT NULL, calls int NOT NULL);
CREATE TABLE IF NOT EXISTS payment (saga_id text PRIMARY KEY, result text NOT NULL);
CREATE TABLE IF NOT EXISTS ledger_entry (saga_id text NOT NULL, kind text NOT NULL, PRIMARY KEY (saga_id, kind));
CREATE TABLE IF NOT EXISTS notify_counter (id int PRIMARY KEY, n bigint NOT NULL);
-- (c2) notify 자연 키(saga, 단계). 기본 구성은 쓰지 않는다(#1259).
CREATE TABLE IF NOT EXISTS notify_key (saga_id text NOT NULL, step text NOT NULL, PRIMARY KEY (saga_id, step));
-- GUI 증거용 대표 run의 saga 시각. reset이 지우지 않는다(run.py --evidence).
CREATE TABLE IF NOT EXISTS evidence_saga (pattern text NOT NULL, scenario text NOT NULL, id text NOT NULL,
    created_at double precision NOT NULL, terminal_at double precision, state text NOT NULL,
    kill_ts double precision NOT NULL, start_ts double precision NOT NULL);
-- GUI 증거용 행렬 결과 요약(run.py evidence-load가 results JSON에서 적재). reset이 지우지 않는다.
CREATE TABLE IF NOT EXISTS evidence_result (name text PRIMARY KEY, pattern text NOT NULL, scenario text NOT NULL, rep int NOT NULL,
    stuck int, inconsistent int, dup_sagas int, dup_excess int, conv_p50 double precision, conv_p95 double precision,
    lat_p50 double precision, lat_p95 double precision, msg_per_saga double precision, bytes_per_saga double precision,
    stmt_per_saga double precision, mu double precision);
