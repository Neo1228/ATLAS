-- ADR-0172: 광고 일일 예산 버킷 hot row 경합 분산. 캠페인/날짜별 예산을 N개 샤드 row로 나눈다.
-- 기존 단일 row는 shard_no=0으로 승계한다. 샤드 한도 합은 원래 일일 한도와 같다(나머지는 마지막 샤드).
-- migration-lint: allow-file add-unique, add-constraint, multi-table-lock -- V44에서 추가한 atlas-ad 전용 table(운영 배포 전, 기존 데이터 0건)의 샤드 스키마 변경

ALTER TABLE ad_budget_bucket ADD COLUMN shard_no smallint NOT NULL DEFAULT 0;

ALTER TABLE ad_budget_bucket DROP CONSTRAINT ad_budget_bucket_pkey;
ALTER TABLE ad_budget_bucket ADD PRIMARY KEY (campaign_id, budget_date, shard_no);

ALTER TABLE ad_budget_bucket DROP CONSTRAINT ad_budget_bucket_limit_won_check;
ALTER TABLE ad_budget_bucket ADD CONSTRAINT ad_budget_bucket_limit_won_nonnegative CHECK (limit_won >= 0);

ALTER TABLE ad_bid_reservation ADD COLUMN shard_no smallint NOT NULL DEFAULT 0;
ALTER TABLE ad_bid_reservation ADD CONSTRAINT ad_bid_reservation_shard_nonnegative CHECK (shard_no >= 0);
