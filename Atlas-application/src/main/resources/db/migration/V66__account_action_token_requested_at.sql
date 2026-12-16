-- ADR-0190: 요청 순서 판별과 토큰 실제 만료 시각을 분리한다.
-- 기존 토큰은 created_at을 요청 시각으로 간주해 backfill한다.
ALTER TABLE account_action_token ADD COLUMN requested_at timestamptz;
UPDATE account_action_token SET requested_at = created_at WHERE requested_at IS NULL;
ALTER TABLE account_action_token ALTER COLUMN requested_at SET NOT NULL;
