-- ADR-0172: 광고 일일 예산 버킷을 샤드로 분산하는 온라인 안전 마이그레이션 시리즈.
-- 1) 샤드 열은 현재 행에 DEFAULT 0으로 메타데이터만 추가한다(표 재작성 0).
ALTER TABLE ad_budget_bucket ADD COLUMN shard_no smallint NOT NULL DEFAULT 0;
