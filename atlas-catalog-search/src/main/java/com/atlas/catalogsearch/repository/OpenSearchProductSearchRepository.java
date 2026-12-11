package com.atlas.catalogsearch.repository;

import com.atlas.catalogsearch.persistence.projection.ProductSearchDocument;
import com.atlas.catalogsearch.persistence.projection.ProductSearchHit;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 후보 3: 검색 엔진(OpenSearch 한 노드, ADR-0168). version-gated upsert는 엔진의 외부 version({@code version_type=external})에
 * 맡긴다. 저장된 version 이하의 색인은 엔진이 409로 거절한다. 순위는 PostgreSQL의 n-gram 겹침 점수와 같지 않다. 한글 형태소
 * 분석 plugin 없이 2~3 글자 ngram tokenizer와 {@code minimum_should_match 40%}로 비슷한 후보 규칙을 흉내 낸 것이라, 두 후보의
 * 상위 결과 일치율은 EXP-190에서 따로 잰다.
 */
@Repository
@ConditionalOnProperty(name = "atlas.catalog-search.store", havingValue = "opensearch")
public class OpenSearchProductSearchRepository implements ProductSearchRepository {
    private static final String INDEX = "product_search";
    private static final String SETTINGS = """
            {"settings":{"number_of_shards":1,"number_of_replicas":0,"refresh_interval":"1s",
              "analysis":{"tokenizer":{"gram":{"type":"ngram","min_gram":2,"max_gram":3,"token_chars":["letter","digit"]}},
                          "analyzer":{"gram":{"type":"custom","tokenizer":"gram","filter":["lowercase"]}}}},
             "mappings":{"properties":{"name":{"type":"text","analyzer":"gram"},"description":{"type":"text","analyzer":"gram"},
               "status":{"type":"keyword"},"online_available":{"type":"boolean"},"seller_id":{"type":"keyword"},
               "primary_category_id":{"type":"keyword"}}}}
            """;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final String baseUrl;

    public OpenSearchProductSearchRepository(
            @Value("${atlas.catalog-search.opensearch.url:http://localhost:9200}") String baseUrl) {
        this.baseUrl = baseUrl.replaceAll("/$", "");
        ensureIndex();
    }

    private void ensureIndex() {
        // 엔진이 아직 뜨는 중일 수 있어 한 번 더 기다린다. 이미 있으면(400 resource_already_exists) 그대로 둔다.
        for (int attempt = 0; ; attempt++) {
            try {
                HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(baseUrl + "/" + INDEX))
                        .header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(SETTINGS)));
                if (response.statusCode() == 200 || response.statusCode() == 400) return;
                throw new IllegalStateException("OpenSearch index create failed status=" + response.statusCode());
            } catch (IllegalStateException exception) {
                if (attempt >= 60) throw exception;
                sleep(1000);
            }
        }
    }

    @Override
    public int upsertIfNewer(List<ProductSearchDocument> documents) {
        if (documents.isEmpty()) return 0;
        StringBuilder bulk = new StringBuilder();
        for (ProductSearchDocument d : documents) {
            bulk.append(mapper.writeValueAsString(Map.of("index", Map.of("_index", INDEX, "_id", d.productId().toString(),
                    "version", d.version(), "version_type", "external")))).append('\n');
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
        String body = mapper.writeValueAsString(Map.of("size", limit, "_source", List.of("name", "description", "seller_id",
                "primary_category_id"), "query", Map.of("bool", Map.of(
                "must", Map.of("multi_match", Map.of("query", query, "fields", List.of("name^2", "description"),
                        "minimum_should_match", "40%")),
                "filter", List.of(Map.of("term", Map.of("status", "ACTIVE")),
                        Map.of("term", Map.of("online_available", true)))))));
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
