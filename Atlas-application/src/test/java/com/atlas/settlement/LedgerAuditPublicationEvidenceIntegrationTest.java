package com.atlas.settlement;

import static com.atlas.settlement.LedgerAuditDataset.SEED;
import static com.atlas.settlement.LedgerAuditNode.JSON;
import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.settlement.dto.response.LedgerAuditResponse.Finding;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;

/** EXP-228 소형 사례. 실제 Prometheus 레지스트리의 측정값만 수집한다. */
@EnabledIfEnvironmentVariable(named = "ATLAS_AUDIT_1343_EVIDENCE", matches = "1")
class LedgerAuditPublicationEvidenceIntegrationTest {
    @Test
    void keepsPublishedGenerationUntilTheNextCompleteResult() throws Exception {
        Path root = Path.of(System.getProperty("atlas.audit.test.root")).toRealPath();
        Path output = Path.of(System.getenv("ATLAS_AUDIT_1343_OUT")).normalize();
        assertThat(System.getenv("ATLAS_AUDIT_1343_MODE")).isEqualTo("evidence");
        assertThat(output.isAbsolute() && output.startsWith(root.resolve(".local").resolve("out/issue-1343"))).isTrue();
        for (Path parent = output; !parent.equals(root); parent = parent.getParent()) {
            assertThat(Files.isSymbolicLink(parent)).isFalse();
        }
        Files.createDirectory(output);

        var input = new LedgerAuditDataset(SEED, 1000, 2, 0, 1, false);
        try (var db = new LedgerAuditDatabase(input, false)) {
            var jdbc = db.copy();
            var settings = db.settings(jdbc, true, true, false, false, 60_000, 3_600_000, true);
            try (var node = new LedgerAuditClient(0, settings, output.resolve("node.log"))) {
                assertThat(node.ready.path("snapshot").path("generation").asLong()).isZero();
                var baseline = round(node, false);
                long last = verify(baseline, "clean", 1, 0);
                retain(output, node, "정상 게시", baseline);

                LedgerAuditOracle.commitMismatch(jdbc);
                try (var connection = jdbc.getDataSource().getConnection()) {
                    LedgerAuditOracle.assertVector("committed", LedgerAuditOracle.readRaw(connection));
                } catch (SQLException failure) {
                    throw new IllegalStateException("별도 연결의 원본 질의 실패", failure);
                }

                node.fault("reject-incomplete");
                var rejected = round(node, true);
                assertThat(verify(rejected, "clean", 1, 1)).isEqualTo(last);
                retain(output, node, "게시 실패", rejected);

                node.fault("");
                var recovered = round(node, false);
                assertThat(verify(recovered, "committed", 2, 1)).isGreaterThan(last);
                retain(output, node, "재실행 게시", recovered);
            }
        }
    }

    private static JsonNode round(LedgerAuditClient node, boolean failed) throws Exception {
        assertThat(node.refresh(System.nanoTime())).isTrue();
        long limit = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        do {
            for (var event : node.scrape().path("events")) {
                assertThat(event.path("type").asString()).isEqualTo("audit");
                assertThat(event.path("failed").asBoolean()).isEqualTo(failed);
                assertThat(event.path("queries").size()).isEqualTo(18);
                for (var query : event.path("queries")) assertThat(query.path("state").asString()).isEqualTo("00000");
                return event;
            }
            TimeUnit.MILLISECONDS.sleep(100);
        } while (System.nanoTime() < limit);
        throw new IllegalStateException("게시 결과 기한 초과");
    }

    private static long verify(JsonNode event, String scenario, long generation, long failures) {
        assertThat(event.path("stable").asBoolean()).isTrue();
        assertThat(event.path("generation").asLong()).isEqualTo(generation);
        assertThat(event.path("failures").asLong()).isEqualTo(failures);
        var vector = event.path("vector");
        var actual = vector.propertyNames().stream().map(key -> new Finding(key, vector.path(key).asLong())).toList();
        LedgerAuditOracle.assertVector(scenario, actual);
        long last = event.path("last").asLong();
        assertThat(last).isPositive();
        return last;
    }

    private static void retain(Path out, LedgerAuditClient node, String phase, JsonNode event) throws Exception {
        append(out, "rounds.jsonl", Map.of("phase", phase, "atMs", System.currentTimeMillis(), "event", event));
        for (int i = 0; i < 3; i++) {
            TimeUnit.MILLISECONDS.sleep(1100);
            var sample = node.evidence();
            String raw = sample.path("metrics").asString();
            assertThat(raw).contains("settlement_ledger_audit_generation", "CAPTURE_SPLIT_MISMATCH", "# EOF");
            append(out, "scrapes.jsonl", Map.of("phase", phase, "sample", sample));
        }
    }

    private static void append(Path out, String file, Map<String, Object> row) throws IOException {
        Files.writeString(out.resolve(file), JSON.writeValueAsString(row) + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
