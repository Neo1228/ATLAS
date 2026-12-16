package com.atlas.catalog.repository;

import com.atlas.catalog.persistence.projection.ProductSearchDocument;
import com.atlas.catalog.persistence.projection.ProductSearchHit;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 후보 3: 검색 엔진(OpenSearch 한 노드, ADR-0168). version-gated upsert는 엔진의 외부 version({@code version_type=external})에
 * 맡긴다. 저장된 version 이하의 색인은 엔진이 409로 거절한다.
 *
 * <p>검색 설정(#1257, EXP-190 후보 C1)은 {@code ProductRepository.searchPublic}의 의미를 플러그인 없는 분석기 설정만으로 옮긴
 * 것이다. 한글 어절은 음절 2-gram, 영숫자 어절은 3-gram이고 어절 앞뒤에 {@code _}를 붙이며(V14의 공백 패딩과 같은 역할),
 * 모든 필드는 {@code boolean} 유사도라 점수는 질의 n-gram 일치 수다. 후보는 이름+설명을 합친 {@code all} 필드에 요구 일치 수
 * {@code -60%}(= n - ⌊0.6n⌋ = ⌈0.4n⌉ = V14의 ⌈2n/5⌉)를 한 번 적용해 만들고, 점수는 {@code all} 일치 수 + 2 x 이름 일치 수,
 * 동점은 이름 토큰 수가 적은 순, {@code _id} 순이다. 질의 쪽 분석기({@code search_analyzer})에 {@code catalog_search_terms}의
 * 조사와 요청 동사 제거 규칙을 {@code pattern_replace}로 옮겨 두었다. 같은 규칙이 SQL 함수(V14)와 이 분석기 설정에 따로 있으므로
 * 바꿀 때 {@code ProductSearchGramContractTest}와 EXP-190의 관련도 측정을 같이 본다.
 *
 * <p>설정이 SQL과 다른 곳(한계): 서로 다른 어절에서 같은 n-gram이 나오면 SQL은 한 번만 세지만 여기는 질의 n-gram마다 센다,
 * 한글과 영숫자가 섞인 질의는 두 문자 종류에 요구 일치 수를 따로 적용한다, 동점 순서의 이름 크기는 중복을 센 토큰 수다.
 * 인덱스의 {@code _meta.analysis_profile}이 {@link #ANALYSIS_PROFILE}과 다르면(옛 설정으로 만든 인덱스) 기동을 거절한다.
 */
public class OpenSearchProductSearchRepository implements ProductSearchRepository {
    private static final String INDEX = "product_search";
    /** 분석 설정의 판. 설정을 바꾸면 올려서 옛 설정으로 만든 인덱스를 거절한다(삭제 후 재색인 필요). */
    static final String ANALYSIS_PROFILE = "grams-v2";
    static final String SETTINGS = """
            {"settings":{"number_of_shards":1,"number_of_replicas":0,"refresh_interval":"1s",
              "analysis":{
                "char_filter":{
                  "ko_only":{"type":"pattern_replace","pattern":"[^가-힣]+","replacement":" "},
                  "ko_pad":{"type":"pattern_replace","pattern":"([가-힣]+)","replacement":"_$1_"},
                  "en_only":{"type":"pattern_replace","pattern":"[^a-zA-Z0-9]+","replacement":" "},
                  "en_pad":{"type":"pattern_replace","pattern":"([a-zA-Z0-9]+)","replacement":"_$1_"},
                  "q_stop":{"type":"pattern_replace","pattern":"(?<![가-힣a-zA-Z0-9])(찾아줘|찾아|찾고|사고|싶어|필요해|필요|추천해줘|추천|주세요|보여줘|있어|있나요|좀|사려고|해줘)(?![가-힣a-zA-Z0-9])","replacement":" "},
                  "q_particle":{"type":"pattern_replace","pattern":"(?<=[가-힣a-zA-Z0-9]{2})(으로|에서|에게|하고|을|를|이|가|은|는|로|에|도|와|과|랑)(?![가-힣a-zA-Z0-9])","replacement":""}},
                "tokenizer":{
                  "g2":{"type":"ngram","min_gram":2,"max_gram":2,"token_chars":["letter","digit","custom"],"custom_token_chars":"_"},
                  "g3":{"type":"ngram","min_gram":3,"max_gram":3,"token_chars":["letter","digit","custom"],"custom_token_chars":"_"}},
                "analyzer":{
                  "ko_g2":{"type":"custom","char_filter":["ko_only","ko_pad"],"tokenizer":"g2","filter":["lowercase"]},
                  "en_g3":{"type":"custom","char_filter":["en_only","en_pad"],"tokenizer":"g3","filter":["lowercase"]},
                  "ko_g2_q":{"type":"custom","char_filter":["q_stop","q_particle","ko_only","ko_pad"],"tokenizer":"g2","filter":["lowercase"]},
                  "en_g3_q":{"type":"custom","char_filter":["q_stop","q_particle","en_only","en_pad"],"tokenizer":"g3","filter":["lowercase"]}}}},
             "mappings":{"_meta":{"analysis_profile":"%s"},"properties":{
               "name":{"type":"text","analyzer":"ko_g2","search_analyzer":"ko_g2_q","similarity":"boolean","copy_to":["all"],
                 "fields":{"en":{"type":"text","analyzer":"en_g3","search_analyzer":"en_g3_q","similarity":"boolean"},
                           "kon":{"type":"token_count","analyzer":"ko_g2"},"enn":{"type":"token_count","analyzer":"en_g3"}}},
               "description":{"type":"text","analyzer":"ko_g2","search_analyzer":"ko_g2_q","similarity":"boolean","copy_to":["all"],
                 "fields":{"en":{"type":"text","analyzer":"en_g3","search_analyzer":"en_g3_q","similarity":"boolean"}}},
               "all":{"type":"text","analyzer":"ko_g2","search_analyzer":"ko_g2_q","similarity":"boolean",
                 "fields":{"en":{"type":"text","analyzer":"en_g3","search_analyzer":"en_g3_q","similarity":"boolean"}}},
               "status":{"type":"keyword"},"online_available":{"type":"boolean"},"seller_id":{"type":"keyword"},
               "primary_category_id":{"type":"keyword"}}}}
            """.formatted(ANALYSIS_PROFILE);
    private static final String REQUIRED_MATCH = "-60%";
    private static final String NAME_TOKENS_SCRIPT = "doc['name.kon'].value + doc['name.enn'].value";
    private static final JsonMapper SEARCH_MAPPER = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final String baseUrl;

    public OpenSearchProductSearchRepository(String baseUrl) {
        this.baseUrl = baseUrl.replaceAll("/$", "");
        ensureIndex();
    }

    private void ensureIndex() {
        // 엔진이 아직 뜨는 중일 수 있어 한 번 더 기다린다. 이미 있으면(400 resource_already_exists) 분석 설정의 판이 같은지 본다.
        for (int attempt = 0; ; attempt++) {
            try {
                HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(baseUrl + "/" + INDEX))
                        .header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(SETTINGS)));
                if (response.statusCode() == 200) return;
                if (response.statusCode() == 400) {
                    verifyProfile();
                    return;
                }
                throw new IllegalStateException("OpenSearch index create failed status=" + response.statusCode());
            } catch (IllegalStateException exception) {
                if (attempt >= 60) throw exception;
                sleep(1000);
            }
        }
    }

    private void verifyProfile() {
        HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(baseUrl + "/" + INDEX + "/_mapping")).GET());
        String profile = mapper.readTree(response.body()).path(INDEX).path("mappings").path("_meta").path("analysis_profile")
                .asString("");
        if (!ANALYSIS_PROFILE.equals(profile)) {
            throw new IllegalStateException("OpenSearch index " + INDEX + " has analysis profile '" + profile + "' but this build needs '"
                    + ANALYSIS_PROFILE + "'. Delete the index and reindex (POST reindex or replay).");
        }
    }

    @Override
    public int upsertIfNewer(List<ProductSearchDocument> documents) {
        if (documents.isEmpty()) return 0;
        StringBuilder bulk = new StringBuilder();
        for (ProductSearchDocument d : documents) {
            // OpenSearch external version은 양수만 허용한다. JPA @Version은 신규 행에서 0이므로 외부 version으로
            // 저장할 때만 1을 더해 0→1, 1→2처럼 단조 순서를 보존한다.
            bulk.append(mapper.writeValueAsString(Map.of("index", Map.of("_index", INDEX, "_id", d.productId().toString(),
                    "version", d.version() + 1, "version_type", "external")))).append('\n');
            bulk.append(mapper.writeValueAsString(Map.of("name", d.name(), "description", d.description() == null ? "" : d.description(),
                    "status", d.status(), "online_available", d.onlineAvailable(), "seller_id", d.sellerId().toString(),
                    "primary_category_id", d.primaryCategoryId().toString()))).append('\n');
        }
        HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(baseUrl + "/_bulk"))
                .header("Content-Type", "application/x-ndjson").POST(HttpRequest.BodyPublishers.ofString(bulk.toString())));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("OpenSearch bulk failed status=" + response.statusCode());
        }
        int applied = 0;
        for (JsonNode item : mapper.readTree(response.body()).path("items")) {
            int status = item.path("index").path("status").asInt();
            if (status == 200 || status == 201) applied++;
            else if (status != 409) throw new IllegalStateException("OpenSearch index item failed status=" + status);
        }
        return applied;
    }

    @Override
    public List<ProductSearchHit> search(String query, int limit) {
        String body = searchBody(query, limit);
        HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(baseUrl + "/" + INDEX + "/_search"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)));
        if (response.statusCode() != 200) throw new IllegalStateException("OpenSearch search failed status=" + response.statusCode());
        List<ProductSearchHit> hits = new ArrayList<>();
        for (JsonNode hit : mapper.readTree(response.body()).path("hits").path("hits")) {
            JsonNode source = hit.path("_source");
            hits.add(new ProductSearchHit(UUID.fromString(hit.path("_id").asString()),
                    UUID.fromString(source.path("seller_id").asString()),
                    UUID.fromString(source.path("primary_category_id").asString()), source.path("name").asString(),
                    source.path("description").asString(), hit.path("_score").asDouble()));
        }
        return hits;
    }

    /** 검색 요청 본문. 후보 조건, 점수, 동점 규칙은 클래스 설명을 따른다. */
    static String searchBody(String query, int limit) {
        Map<String, Object> allMatch = Map.of("match", Map.of("all", Map.of("query", query, "minimum_should_match", REQUIRED_MATCH)));
        Map<String, Object> allEnMatch = Map.of("match",
                Map.of("all.en", Map.of("query", query, "minimum_should_match", REQUIRED_MATCH)));
        Map<String, Object> nameMatch = Map.of("match", Map.of("name", Map.of("query", query, "boost", 2)));
        Map<String, Object> nameEnMatch = Map.of("match", Map.of("name.en", Map.of("query", query, "boost", 2)));
        Map<String, Object> tokensSort = Map.of("_script", Map.of("type", "number", "order", "asc",
                "script", Map.of("lang", "painless", "source", NAME_TOKENS_SCRIPT)));
        return SEARCH_MAPPER.writeValueAsString(Map.of(
                "size", limit,
                "track_scores", true,
                "_source", List.of("name", "description", "seller_id", "primary_category_id"),
                "query", Map.of("bool", Map.of(
                        "filter", List.of(Map.of("term", Map.of("status", "ACTIVE")),
                                Map.of("term", Map.of("online_available", true))),
                        "must", List.of(Map.of("bool", Map.of("should", List.of(allMatch, allEnMatch),
                                "minimum_should_match", 1))),
                        "should", List.of(nameMatch, nameEnMatch))),
                "sort", List.of(Map.of("_score", "desc"), tokensSort, Map.of("_id", "asc"))));
    }

    @Override
    public long count() {
        HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(baseUrl + "/" + INDEX + "/_count")).GET());
        return mapper.readTree(response.body()).path("count").asLong();
    }

    private HttpResponse<String> send(HttpRequest.Builder request) {
        try {
            return http.send(request.timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException exception) {
            throw new IllegalStateException("OpenSearch request failed", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("OpenSearch request interrupted", exception);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("OpenSearch wait interrupted", exception);
        }
    }
}
