-- ADR-0174: 캠페인 pacing과 frequency cap 설정을 기록한다.
-- migration-lint: allow-file add-constraint -- atlas-ad 전용 table, 운영 배포 전이며 기존 행은 default로 채운다.
ALTER TABLE ad_campaign
    ADD COLUMN pacing varchar(8) NOT NULL DEFAULT 'ASAP',
    ADD COLUMN frequency_cap_limit integer NOT NULL DEFAULT 0,
    ADD COLUMN frequency_cap_window_seconds integer NOT NULL DEFAULT 3600;

ALTER TABLE ad_campaign
    ADD CONSTRAINT ad_campaign_pacing_valid CHECK (pacing IN ('ASAP', 'EVEN')),
    ADD CONSTRAINT ad_campaign_frequency_cap_limit_nonnegative CHECK (frequency_cap_limit >= 0),
    ADD CONSTRAINT ad_campaign_frequency_cap_window_positive CHECK (frequency_cap_window_seconds > 0);
