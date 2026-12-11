package com.atlas.catalog.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * read model DB의 n-gram 함수 두 개는 atlas-application V14의 복사본이다(ADR-0168). 원본의 상품 n-gram 규칙과 read model의
 * 검색어 규칙이 어긋나면 결과가 조용히 달라지므로, 함수 본문이 같은지 두 migration 파일에서 직접 비교한다.
 */
class ProductSearchGramContractTest {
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
