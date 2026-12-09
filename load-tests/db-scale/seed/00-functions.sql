-- seed 헬퍼 함수. 모든 값은 주문 번호 i 의 순수 함수라 청크로 나눠 적재해도 같은 데이터가 된다.
CREATE SCHEMA IF NOT EXISTS seed;

CREATE OR REPLACE FUNCTION seed.rnd(i bigint, salt int) RETURNS float8
    LANGUAGE sql IMMUTABLE PARALLEL SAFE AS
$$ SELECT (hashint8(i * 64 + salt)::bigint & 2147483647)::float8 / 2147483648.0 $$;

-- 주문 i 의 생성 시각: 2025-01-01 부터 평균 5초에 주문 1건
CREATE OR REPLACE FUNCTION seed.ts(i bigint) RETURNS timestamptz
    LANGUAGE sql IMMUTABLE PARALLEL SAFE AS
$$ SELECT timestamptz '2025-01-01 00:00:00+00'
       + (i * 5000 + floor(seed.rnd(i, 0) * 4000)::bigint) * interval '1 millisecond' $$;

-- UUIDv7 모양(앞 48비트 Unix ms)이면서 i 로 재현 가능한 id
CREATE OR REPLACE FUNCTION seed.tuuid(i bigint, t timestamptz, salt int) RETURNS uuid
    LANGUAGE sql IMMUTABLE PARALLEL SAFE AS
$$ SELECT format('%s-%s-7%s-8%s-%s',
                 substr(lpad(to_hex((extract(epoch FROM t) * 1000)::bigint), 12, '0'), 1, 8),
                 substr(lpad(to_hex((extract(epoch FROM t) * 1000)::bigint), 12, '0'), 9, 4),
                 substr(md5(salt || ':' || i), 1, 3), substr(md5(salt || ':' || i), 4, 3),
                 substr(md5(salt || ':' || i), 7, 12))::uuid $$;

CREATE OR REPLACE FUNCTION seed.uid(tag text, i bigint) RETURNS uuid
    LANGUAGE sql IMMUTABLE PARALLEL SAFE AS
$$ SELECT md5(tag || ':' || i)::uuid $$;

-- 판매자 20,000명, 상위 판매자에게 쏠리는 분포(r^3). 1위 판매자가 주문의 약 3.7%
CREATE OR REPLACE FUNCTION seed.seller_idx(i bigint) RETURNS bigint
    LANGUAGE sql IMMUTABLE PARALLEL SAFE AS
$$ SELECT 1 + floor(20000 * power(seed.rnd(i, 1), 3))::bigint $$;

-- 구매자 2,000,000명, 상위 구매자에게 쏠리는 분포(r^2)
CREATE OR REPLACE FUNCTION seed.buyer_idx(i bigint) RETURNS bigint
    LANGUAGE sql IMMUTABLE PARALLEL SAFE AS
$$ SELECT 1 + floor(2000000 * power(seed.rnd(i, 2), 2))::bigint $$;

CREATE OR REPLACE FUNCTION seed.is_cart(i bigint) RETURNS boolean
    LANGUAGE sql IMMUTABLE PARALLEL SAFE AS
$$ SELECT seed.rnd(i, 3) < 0.7 $$;

-- PAID 80%, EXPIRED 6%, CANCELLED 4%, FAILED 3%, 나머지 7%는 PAID 로 둔다. 미해결 상태는 극소수
CREATE OR REPLACE FUNCTION seed.ostate(i bigint) RETURNS text
    LANGUAGE sql IMMUTABLE PARALLEL SAFE AS
$$ SELECT CASE
        WHEN r < 0.80 THEN 'PAID'
        WHEN r < 0.86 THEN 'EXPIRED'
        WHEN r < 0.90 THEN 'CANCELLED'
        WHEN r < 0.93 THEN 'FAILED'
        WHEN r < 0.9325 THEN 'PAYMENT_PENDING'
        WHEN r < 0.9350 THEN 'RESERVED'
        WHEN r < 0.9355 THEN 'PAYMENT_UNKNOWN'
        ELSE 'PAID' END
   FROM (SELECT seed.rnd(i, 4) AS r) x $$;

CREATE OR REPLACE FUNCTION seed.item_count(i bigint) RETURNS int
    LANGUAGE sql IMMUTABLE PARALLEL SAFE AS
$$ SELECT CASE WHEN seed.rnd(i, 5) < 0.5 THEN 1 ELSE 2 END $$;

-- 환불: PAID 의 3%, CANCELLED 전부
CREATE OR REPLACE FUNCTION seed.has_refund(i bigint) RETURNS boolean
    LANGUAGE sql IMMUTABLE PARALLEL SAFE AS
$$ SELECT (seed.ostate(i) = 'PAID' AND seed.rnd(i, 6) < 0.03) OR seed.ostate(i) = 'CANCELLED' $$;
