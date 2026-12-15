-- ADR-0174: PAID 주문 항목에서 귀속한 전환 가치(micro-won)를 기록한다.
ALTER TABLE ad_event ADD COLUMN value_micros bigint;
-- migration-lint: allow-file add-constraint -- atlas-ad 전용 table, 운영 배포 전이며 기존 행은 NULL 허용.
ALTER TABLE ad_event ADD CONSTRAINT ad_event_value_nonnegative CHECK (value_micros IS NULL OR value_micros >= 0);
