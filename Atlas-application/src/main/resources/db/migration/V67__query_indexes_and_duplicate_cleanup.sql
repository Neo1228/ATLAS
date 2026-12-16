-- 인프라 데이터 구조·활용 보정: 커서·부분 조회 인덱스와 중복 인덱스 정리.
-- migration-lint: allow-file create-index -- 조회 경로 인덱스 보강. 운영 대형 DB에서는 같은 이름·정의로 CONCURRENTLY 선생성 가능.

-- event_inbox는 (consumer, event_id) PK 외에 상태별 조회가 없어 gauge count(*)가 표 전체를 스캔한다.
CREATE INDEX IF NOT EXISTS event_inbox_claimed_idx ON event_inbox (claimed_at) WHERE status = 'CLAIMED';
CREATE INDEX IF NOT EXISTS event_inbox_done_idx ON event_inbox (done_at) WHERE status = 'DONE';

-- 감사 relay의 (tx_id, event_id) keyset 정렬을 인덱스 순서와 맞춘다.
CREATE INDEX IF NOT EXISTS domain_audit_event_tx_event_idx ON domain_audit_event (tx_id, event_id);

-- 클릭 조회는 (bid_id, event_type='CLICK') 조건이라 부분 인덱스로 좁힌다.
CREATE INDEX IF NOT EXISTS ad_event_click_idx ON ad_event (bid_id) WHERE event_type = 'CLICK';

-- Seller 캠페인 목록 정렬과 일치한다.
CREATE INDEX IF NOT EXISTS ad_campaign_seller_created_idx ON ad_campaign (seller_id, created_at DESC, campaign_id);

-- V43의 부분 인덱스와 V63의 인덱스가 동일한 정의로 중복됐다. 예전 이름을 남긴다.
DROP INDEX IF EXISTS product_change_event_unpublished_lease_idx;

-- (conversion_event_id, source_type, source_id) 유일 인덱스의 prefix와 겹치는 별도 인덱스를 제거한다.
DROP INDEX IF EXISTS ad_conversion_adjustment_event_idx;
