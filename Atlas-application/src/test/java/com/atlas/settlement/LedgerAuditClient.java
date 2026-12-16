package com.atlas.settlement;

import static com.atlas.settlement.LedgerAuditNode.JSON;
import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.settlement.LedgerAuditDataset.Job;
import com.atlas.settlement.LedgerAuditNode.Command;
import com.atlas.settlement.LedgerAuditNode.Settings;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;

/** 측정 전 왕복 시간이 가장 짧은 표본으로 자식의 단조 시계를 부모 기준에 맞춘다. */
final class LedgerAuditClient implements AutoCloseable {
    private final Process process;
    private final PrintWriter writer;
    private final BufferedReader reader;
    final int number;
    final JsonNode ready;
    private long offset;
    private long uncertainty = Long.MAX_VALUE;

    LedgerAuditClient(int number, Settings settings, Path log) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var command = new ArrayList<>(List.of(java, "-Xms512m", "-Xmx1g"));
        if (settings.evidence()) command.add("-XX:ActiveProcessorCount=2");
        command.addAll(List.of("-cp", System.getProperty("atlas.audit.test.classpath"), LedgerAuditNode.class.getName()));
        var builder = new ProcessBuilder(command);
        builder.environment().clear();
        builder.environment().put("LANG", "en_US." + "UTF-8");
        builder.redirectError(log.toFile());
        this.number = number;
        process = builder.start();
        writer = new PrintWriter(process.getOutputStream(), true, StandardCharsets.UTF_8);
        reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        try {
            writer.println(JSON.writeValueAsString(settings));
            ready = read(150);
            assertThat(ready.path("status").asString()).isEqualTo("READY");
            assertThat(ready.path("pid").asLong()).isEqualTo(process.pid());
            for (int sample = 0; sample < 9; sample++) {
                long before = System.nanoTime();
                long remote = send("PING", 0, List.of(), "").path("now").asLong();
                long after = System.nanoTime();
                long radius = (after - before) / 2;
                if (radius < uncertainty) {
                    offset = remote - before - radius;
                    uncertainty = radius;
                }
            }
            assertThat(uncertainty).isLessThan(25_000_000L);
        } catch (Exception | Error failure) {
            close();
            throw failure;
        }
    }

    private JsonNode read(int timeoutSeconds) throws Exception {
        var line = new FutureTask<>(reader::readLine);
        Thread.startVirtualThread(line);
        String result = line.get(timeoutSeconds, TimeUnit.SECONDS);
        if (result == null) throw new IOException("자식 JVM의 응답 누락: " + number);
        return JSON.readTree(result);
    }

    private JsonNode send(String op, long when, List<Job> jobs, String fault) throws Exception {
        writer.println(JSON.writeValueAsString(new Command(op, when, jobs, fault)));
        return read(15);
    }

    Map<String, Object> identity() {
        return Map.of("node", number, "ready", ready, "offset", offset, "uncertainty", uncertainty);
    }

    void start(long base, List<Job> jobs) throws Exception {
        assertThat(send("START", base + offset, jobs, "").path("accepted").asInt()).isEqualTo(jobs.size());
    }

    boolean refresh(long at) throws Exception {
        return send("REFRESH", at + offset, List.of(), "").path("fresh").asBoolean();
    }

    void fault(String mode) throws Exception {
        assertThat(send("FAULT", 0, List.of(), mode).path("fault").asString()).isEqualTo(mode);
    }

    JsonNode scrape() throws Exception {
        return send("SCRAPE", 0, List.of(), "");
    }

    JsonNode evidence() throws Exception {
        return send("METRICS", 0, List.of(), "");
    }

    long adjusted(long local) {
        return local + offset;
    }

    void stopAtBarrier() throws Exception {
        assertThat(process.isAlive()).isTrue();
        process.destroyForcibly();
        assertThat(process.waitFor(Duration.ofSeconds(10))).isTrue();
    }

    @Override
    public void close() {
        try {
            if (process.isAlive()) {
                writer.println(JSON.writeValueAsString(new Command("STOP", 0, List.of(), "")));
                if (!process.waitFor(Duration.ofSeconds(40))) process.destroyForcibly();
            }
            writer.close();
            reader.close();
        } catch (InterruptedException interrupted) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    static final class Group implements AutoCloseable {
        final List<LedgerAuditClient> nodes = new ArrayList<>();

        @Override
        public void close() {
            for (var node : nodes) node.close();
        }
    }
}
