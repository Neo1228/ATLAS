-- ADR-0190: 요청 순서 판별과 토큰 실제 만료 시각을 분리한다.
-- 기존 토큰은 requested_at이 null이므로 조회에서 created_at을 fallback한다.
ALTER TABLE account_action_token ADD COLUMN requested_at timestamptz;
