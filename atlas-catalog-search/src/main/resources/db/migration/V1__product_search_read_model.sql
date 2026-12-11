-- ADR-0168: 상품 검색 read model(별도 PostgreSQL). 상품 변경 이벤트의 version-gated upsert 대상이다.
--
-- n-gram 함수 두 개는 atlas-application V14의 정의를 그대로 복사한 것이다. read model DB는 원본 DB와 분리되어 함수를
-- 공유하지 못하고, 검색어 정규화(catalog_search_terms)와 상품 n-gram 규칙이 어긋나면 결과가 달라지므로
-- CatalogSearchGramContractTest가 두 파일의 함수 본문이 같은지 비교한다.
CREATE FUNCTION catalog_search_grams(input text) RETURNS text[]
LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
    SELECT COALESCE(array_agg(DISTINCT substr(r.padded, i, r.n)), '{}')
    FROM (
        SELECT ' ' || m[1] || ' ' AS padded, CASE WHEN m[1] ~ '^[가-힣]' THEN 2 ELSE 3 END AS n
        FROM regexp_matches(lower(COALESCE(input, '')), '([가-힣]+|[0-9a-z]+)', 'g') AS m
    ) r
    CROSS JOIN LATERAL generate_series(1, length(r.padded) - r.n + 1) AS i
$$;

CREATE FUNCTION catalog_search_terms(input text) RETURNS text
LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
    SELECT COALESCE(string_agg(t, ' ' ORDER BY ord), '')
    FROM (
        SELECT CASE WHEN char_length(w) > 2
                    THEN regexp_replace(w, '(으로|에서|에게|하고|을|를|이|가|은|는|로|에|도|와|과|랑)$', '')
                    ELSE w END AS t, ord
        FROM regexp_split_to_table(lower(COALESCE(input, '')), '[^0-9a-z가-힣]+') WITH ORDINALITY AS s(w, ord)
        WHERE w <> '' AND w NOT IN ('찾아줘', '찾아', '찾고', '사고', '싶어', '필요해', '필요', '추천', '추천해줘',
                                    '주세요', '보여줘', '있어', '있나요', '좀', '사려고', '해줘')
    ) x
$$;


CREATE TABLE product_search (
    product_id uuid PRIMARY KEY,
    version bigint NOT NULL,
    seller_id uuid NOT NULL,
    primary_category_id uuid NOT NULL,
    name text NOT NULL,
    description text,
    status varchar(16) NOT NULL,
    online_available boolean NOT NULL,
    search_name_grams text[] GENERATED ALWAYS AS (catalog_search_grams(name)) STORED,
    search_grams text[] GENERATED ALWAYS AS (catalog_search_grams(name || ' ' || COALESCE(description, ''))) STORED,
    indexed_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX product_search_grams_idx ON product_search USING gin (search_grams);
