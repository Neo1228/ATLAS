-- EXP-190, ADR-0168: 상품 검색 read model 동기화용 변경 이벤트 outbox.

-- 상품 변경 순번. Hibernate @Version이 JPA 경로의 모든 변경(상태, 채널 노출)에서 1씩 올린다.
-- 이벤트 소비자는 이 값이 낮은 이벤트를 무시한다(version-gated upsert). 기존 행은 0이고 열 추가는 table rewrite 없이 끝난다.
ALTER TABLE product ADD COLUMN version bigint NOT NULL DEFAULT 0;

-- 변경 알림 outbox. 이벤트 본문은 relay가 보낼 때 product 현재 상태로 만든다(같은 상품의 밀린 행은 한 이벤트로 합쳐진다).
-- 그래서 행은 상품 id와 변경 시각만 가진다. published_at 이 null인 행이 아직 Kafka로 나가지 않은 변경이다.
CREATE TABLE product_change_event (
    event_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    product_id uuid NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz
);

CREATE INDEX product_change_event_unpublished_idx ON product_change_event (event_id) WHERE published_at IS NULL;
