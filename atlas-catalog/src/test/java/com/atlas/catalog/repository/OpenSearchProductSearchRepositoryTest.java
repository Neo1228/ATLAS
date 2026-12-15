package com.atlas.catalog.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import org.junit.jupiter.api.Nested;

/**
 * 후보 C1(EXP-190 #1257)의 분석 설정과 검색 본문 계약. 질의 정규화 규칙은 SQL 함수 {@code catalog_search_terms}(V14)를
 * {@code pattern_replace}로 옮긴 것이라 같은 입력이 같은 결과를 내는지 설정의 정규식을 직접 꺼내 확인한다. 엔진 없이 도는 시험이며,
 * 엔진 위의 일치율은 load-tests/event-platform/b-catalog-read-model/relevance_variants.py가 잰다.
 */
class OpenSearchProductSearchRepositoryTest {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final JsonNode SETTINGS = MAPPER.readTree(OpenSearchProductSearchRepository.SETTINGS);

    @Test
    void indexSettingsAreValidJsonWithProfileAndOnlyPluginFreeAnalysis() {
        assertThat(SETTINGS.path("mappings").path("_meta").path("analysis_profile").asString())
                .isEqualTo(OpenSearchProductSearchRepository.ANALYSIS_PROFILE);
        JsonNode analysis = SETTINGS.path("settings").path("analysis");
        assertThat(analysis.path("analyzer").propertyNames()).containsExactlyInAnyOrder("ko_g2", "en_g3", "ko_g2_q",
                "en_g3_q");
        analysis.path("tokenizer").forEach(tokenizer -> assertThat(tokenizer.path("type").asString()).isEqualTo("ngram"));
        assertThat(analysis.path("tokenizer").path("g2").path("min_gram").asInt()).isEqualTo(2);
        assertThat(analysis.path("tokenizer").path("g2").path("max_gram").asInt()).isEqualTo(2);
        assertThat(analysis.path("tokenizer").path("g3").path("min_gram").asInt()).isEqualTo(3);
        assertThat(analysis.path("tokenizer").path("g3").path("max_gram").asInt()).isEqualTo(3);
    }

    @Test
    void queryNormalizationMatchesCatalogSearchTermsForTheLabelledQueries() {
        Pattern stop = pattern("q_stop");
        Pattern particle = pattern("q_particle");
        assertThat(normalize("운동화를", stop, particle)).isEqualTo("운동화");
        assertThat(normalize("검은색으로", stop, particle)).isEqualTo("검은색");
        assertThat(normalize("가방이", stop, particle)).isEqualTo("가방");
        assertThat(normalize("키보드는", stop, particle)).isEqualTo("키보드");
        assertThat(normalize("등산화로", stop, particle)).isEqualTo("등산화");
        assertThat(normalize("텀블러가 필요해", stop, particle).trim()).isEqualTo("텀블러");
        assertThat(normalize("패딩을 사고 싶어", stop, particle).replaceAll("\\s+", " ").trim()).isEqualTo("패딩");
        assertThat(normalize("이어폰을 찾아줘", stop, particle).replaceAll("\\s+", " ").trim()).isEqualTo("이어폰");
        // 영숫자와 두 글자 이하 어절은 그대로(SQL은 3글자 이상 어절의 끝 조사만 뗀다)
        assertThat(normalize("running shoes", stop, particle)).isEqualTo("running shoes");
        assertThat(normalize("이가", stop, particle)).isEqualTo("이가");
        assertThat(normalize("20000mAh 보조배터리", stop, particle)).isEqualTo("20000mAh 보조배터리");
    }

    @Test
    void searchBodyFiltersOnPublicProductsAndOrdersByScoreThenNameTokensThenId() {
        JsonNode body = MAPPER.readTree(OpenSearchProductSearchRepository.searchBody("운동화를", 5));
        assertThat(body.path("size").asInt()).isEqualTo(5);
        assertThat(body.path("track_scores").asBoolean()).isTrue();
        JsonNode bool = body.path("query").path("bool");
        assertThat(bool.path("filter").toString()).contains("\"status\":\"ACTIVE\"").contains("\"online_available\":true");
        assertThat(bool.path("must").toString()).contains("\"minimum_should_match\":\"-60%\"").contains("\"all\"")
                .contains("\"all.en\"");
        assertThat(bool.path("should").toString()).contains("\"boost\":2");
        JsonNode sort = body.path("sort");
        assertThat(sort.size()).isEqualTo(3);
        assertThat(sort.get(0).path("_score").asString()).isEqualTo("desc");
        assertThat(sort.get(1).path("_script").path("script").path("source").asString()).contains("name.kon").contains("name.enn");
        assertThat(sort.get(2).path("_id").asString()).isEqualTo("asc");
    }

    private static Pattern pattern(String charFilter) {
        return Pattern.compile(SETTINGS.path("settings").path("analysis").path("char_filter").path(charFilter).path("pattern")
                .asString());
    }

    private static String normalize(String text, Pattern stop, Pattern particle) {
        return particle.matcher(stop.matcher(text).replaceAll(" ")).replaceAll("");
    }

    @Nested
    static class ProductSearchGramContractTest {

        @Test
        void readModelGramFunctionsMatchTheOriginDefinitions() throws IOException {
            Path root = repositoryRoot();
            String origin = Files.readString(root.resolve(
                    "atlas-application/src/main/resources/db/migration/V14__product_search_grams_and_shopping_assistant.sql"));
            String copy = Files.readString(root.resolve(
                    "atlas-catalog/src/main/resources/db/catalog-search/V1__product_search_read_model.sql"));
            for (String name : new String[] {"catalog_search_grams", "catalog_search_terms"}) {
                assertThat(normalize(definition(copy, name))).as(name).isEqualTo(normalize(definition(origin, name)));
            }
        }

        private static String definition(String sql, String name) {
            Matcher matcher = Pattern.compile("CREATE FUNCTION " + name + "\\(.*?\\$\\$;?(?=\\s*(?:--|CREATE|ALTER|$))",
                    Pattern.DOTALL).matcher(sql);
            assertThat(matcher.find()).as(name + " defined").isTrue();
            return matcher.group();
        }

        private static String normalize(String sql) {
            return sql.replaceAll("\\s+", " ").trim();
        }

        private static Path repositoryRoot() {
            Path path = Path.of("").toAbsolutePath();
            while (path != null && !Files.exists(path.resolve("settings.gradle"))) path = path.getParent();
            return path;
        }

    }
}
