package com.atlas.payment;

import com.atlas.support.SharedPostgresContainer;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** 부모가 시작한 자식만 다루며, 시작·응답 실패에는 제한된 진단을 붙인다. */
final class ApprovalNodeProcess implements AutoCloseable {
    private final BlockingQueue<String> responses = new LinkedBlockingQueue<>();
    private final Deque<String> diagnostics = new ArrayDeque<>();
    private final Map<String, Long> entries = new ConcurrentHashMap<>();
    private final String role;
    private final ApprovalScenarioDispatcher trace;
    private final Process child;
    private final BufferedWriter commands;
    private final long pid;
    private int port;
    private boolean verified;

    ApprovalNodeProcess(String role, SharedPostgresContainer db, int fixturePort, boolean poller,
            ApprovalScenarioDispatcher trace) throws IOException, InterruptedException {
        this.role = role;
        this.trace = trace;
        String fixture = "http://127.0.0.1:" + fixturePort;
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xms256m", "-Xmx768m", "-XX:ActiveProcessorCount=2",
                "-Dspring.config.location=" + property("config"), "-Dlogging.level.root=ERROR",
                "-Dspring.main.banner-mode=off", "-Datlas.payment.bok-ecos.base-url=" + fixture,
                "-Datlas.order-inventory-reservation.enabled=false",
                "-Dmanagement.endpoints.web.exposure.include=health,prometheus",
                "-Dspring.mail.host=127.0.0.1", "-Dspring.mail.port=1", "-Dspring.mail.test-connection=false",
                "-cp", property("classpath"), ApprovalReentryNode.class.getName()).redirectErrorStream(true);
        var env = builder.environment();
        env.clear();
        env.put("ATLAS_AUTH_1342_CHILD", "1");
        env.put("ATLAS_SERVER_ADDRESS", "127.0.0.1");
        env.put("ATLAS_SERVER_PORT", "0");
        env.put("ATLAS_DB_URL", db.getJdbcUrl());
        env.put("ATLAS_DB_USER", db.getUsername());
        env.put("ATLAS_DB_PASSWORD", db.getPassword());
        env.put("ATLAS_DB_POOL_MAX", "10");
        // 이 계약 시험은 입장 제한이 아닌 승인 점유를 검사한다. 20건도 컨트롤러에 진입시킨다.
        env.put("ATLAS_LOAD_SHEDDING_DRY_RUN", "true");
        env.put("ATLAS_JWT_SIGNING_SECRET", Base64.getEncoder().encodeToString(
                "approval-1342-synthetic-local-signing-material".getBytes(StandardCharsets.UTF_8)));
        env.put("ATLAS_PAYMENT_PROVIDER", "paypal");
        env.put("ATLAS_PUBLIC_BASE_URL", fixture);
        env.put("PAYPAL_BASE_URL", fixture);
        env.put("ATLAS_PAYPAL_CAPTURE_BASE_URL", fixture);
        env.put("ATLAS_PAYPAL_LOCAL_PROXY_ENABLED", "true");
        env.put("PAYPAL_CLIENT_ID", "approval-local");
        env.put("PAYPAL_CLIENT_SECRET", "approval-local-only");
        env.put("PAYPAL_WEBHOOK_ID", "approval-local-hook");
        env.put("BOK_ECOS_API_KEY", "local");
        env.put("ATLAS_EXCHANGE_RATE_PROVIDER", "bok-ecos");
        env.put("ATLAS_SCHEDULING_ENABLED", "false");
        env.put("ATLAS_PAYMENT_RECOVERY_WORKER_ENABLED", Boolean.toString(poller));
        env.put("ATLAS_PAYPAL_WEBHOOK_RETRY_ENABLED", "false");
        env.put("ATLAS_ACCOUNT_NOTIFICATION_WORKER_ENABLED", "false");
        child = builder.start();
        pid = child.pid();
        commands = child.outputWriter(StandardCharsets.UTF_8);
        Thread.ofPlatform().name("approval-" + role).daemon().start(this::read);
        try {
            String[] ready = receive(150).split(" ");
            if (ready.length != 5 || !ready[0].equals("READY") || pid != Long.parseLong(ready[1])
                    || !ApprovalReentryNode.fingerprint().equals(ready[3])
                    || !Boolean.toString(poller).equals(ready[4])) {
                throw new IllegalStateException("Unverified approval process");
            }
            port = Integer.parseInt(ready[2]);
            if (port < 1 || port > 65535) throw new IllegalStateException("Invalid loopback port");
            verified = true;
        } finally {
            if (!verified) close();
        }
    }

    static String property(String name) {
        return Objects.requireNonNull(System.getProperty("atlas.auth1342." + name), "Missing opt-in test property");
    }

    long pid() { return pid; }

    String role() { return role; }

    String scrapeTarget() {
        if (!verified || !child.isAlive()) throw new IllegalStateException("No active trial process");
        return "127.0.0.1:" + port;
    }

    URI endpoint(ApprovalScenarioDispatcher.Trial trial) {
        return URI.create("http://127.0.0.1:" + port + "/api/checkouts/" + trial.owner
                + "/payment/return?token=" + trial.order());
    }

    long entry(String marker) {
        return entries.getOrDefault(marker, Long.MAX_VALUE);
    }

    String command(String input) throws IOException, InterruptedException {
        if (!verified || !child.isAlive()) throw new IllegalStateException("No active trial process");
        write(input);
        return receive(45);
    }

    void interruptTrial() throws InterruptedException {
        if (!verified || child.pid() != pid || !child.isAlive()) {
            throw new IllegalStateException("Not the owned trial child");
        }
        child.destroyForcibly();
        if (!child.waitFor(10, TimeUnit.SECONDS)) throw new IllegalStateException("Trial process did not terminate");
        verified = false;
    }

    private void read() {
        try (var output = child.inputReader(StandardCharsets.UTF_8)) {
            String line;
            while ((line = output.readLine()) != null) {
                if (!line.startsWith(ApprovalReentryNode.PREFIX)) {
                    // 부모가 명시한 시험값만 쓰며, 부팅 설명 일부는 여러 줄이라 연속된 끝부분을 보존한다.
                    synchronized (diagnostics) {
                        if (diagnostics.size() == 28) diagnostics.removeFirst();
                        diagnostics.addLast(line.substring(0, Math.min(line.length(), 500)));
                    }
                    continue;
                }
                String message = line.substring(ApprovalReentryNode.PREFIX.length());
                if (message.startsWith("ENTER ")) {
                    String marker = message.substring(6);
                    long received = System.nanoTime();
                    entries.put(marker, received);
                    trace.trace(Integer.parseInt(marker.split(":")[0]), role, "enter", received, received, 0);
                } else {
                    responses.add(message);
                }
            }
        } catch (IOException interrupted) {
            // EOF/중단 모두 대기 중인 호출에 종료를 알린다.
        } finally {
            responses.add("EXIT");
        }
    }

    private void write(String input) throws IOException {
        commands.write(input);
        commands.newLine();
        commands.flush();
    }

    private String receive(int seconds) throws InterruptedException {
        String message = responses.poll(seconds, TimeUnit.SECONDS);
        if (message == null || message.equals("EXIT")) {
            synchronized (diagnostics) {
                throw new IllegalStateException("No response from " + role + ": " + String.join(" | ", diagnostics));
            }
        }
        return message;
    }

    @Override
    public void close() {
        if (!child.isAlive()) return;
        try {
            if (verified) write("STOP");
            if (!verified || !child.waitFor(20, TimeUnit.SECONDS)) {
                child.destroyForcibly();
                if (!child.waitFor(10, TimeUnit.SECONDS)) throw new IllegalStateException("Child did not stop");
            }
        } catch (IOException failure) {
            child.destroyForcibly();
            throw new UncheckedIOException(failure);
        } catch (InterruptedException interrupted) {
            child.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}
