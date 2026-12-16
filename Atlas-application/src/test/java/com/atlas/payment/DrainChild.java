package com.atlas.payment;

import static com.atlas.payment.PaymentDrainNode.check;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 부모가 직접 띄운 프로세스만 종료한다. 제어 파이프의 JWT와 임시 자격 증명은 기록하지 않는다. */
final class DrainChild implements AutoCloseable {
    private final Process process;
    private final PrintWriter commands;
    private final BlockingQueue<String> answers = new LinkedBlockingQueue<>();
    private final Queue<String> trace = new ConcurrentLinkedQueue<>();
    private final Queue<String> errors = new ArrayDeque<>();
    private final Consumer<String> report;
    private final String name;
    final int http;
    final int management;

    DrainChild(String name, PostgreSQLContainer database, String key, String provider, String fx,
            boolean manual, Consumer<String> report) throws Exception {
        this.name = name;
        this.report = report;
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx512m", "-XX:ActiveProcessorCount=2", "-cp", System.getProperty("atlas.drain.classpath"),
                PaymentDrainNode.class.getName()).redirectErrorStream(true);
        var env = builder.environment();
        env.clear();
        env.put("DRAIN_CONFIG", System.getProperty("atlas.drain.config"));
        env.put("DRAIN_MODE", manual ? "manual" : "normal");
        env.put("DRAIN_FX", fx);
        env.put("ATLAS_DB_URL", database.getJdbcUrl());
        env.put("ATLAS_DB_USER", database.getUsername());
        env.put("ATLAS_DB_PASSWORD", database.getPassword());
        env.put("ATLAS_JWT_SIGNING_SECRET", key);
        env.put("ATLAS_PUBLIC_BASE_URL", "http://127.0.0.1:18080");
        env.put("ATLAS_PAYMENT_PROVIDER", "paypal");
        env.put("ATLAS_PAYPAL_LOCAL_PROXY_ENABLED", "true");
        env.put("PAYPAL_BASE_URL", provider);
        env.put("BOK_ECOS_API_KEY", "local-test-key");
        env.put("PAYPAL_CLIENT_ID", "local-test-client");
        env.put("PAYPAL_CLIENT_SECRET", "local-test-secret");
        env.put("PAYPAL_WEBHOOK_ID", "local-test-webhook");
        process = builder.start();
        commands = new PrintWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8), true);
        Thread.startVirtualThread(this::readEvents);
        try {
            String[] ports = receive(120).split(" ");
            check(ports.length == 4 && ports[0].equals("READY") && Long.parseLong(ports[3]) == process.pid(), "pid");
            http = Integer.parseInt(ports[1]);
            management = Integer.parseInt(ports[2]);
            check(http != management, "port overlap");
        } catch (Exception failure) {
            close();
            throw failure;
        }
    }

    private void readEvents() {
        try (BufferedReader in = process.inputReader(StandardCharsets.UTF_8)) {
            String line;
            while ((line = in.readLine()) != null) {
                if (!line.startsWith("DRAIN ")) {
                    if (line.contains("Exception") || line.contains("Error")) {
                        synchronized (errors) {
                            if (errors.size() >= 8) errors.poll();
                            errors.add(line.split(":", 2)[0].replaceAll("[^a-zA-Z0-9. ]", "").trim());
                        }
                    }
                    continue;
                }
                String value = line.substring(6);
                if (value.startsWith("OK ") || value.startsWith("ERROR ") || value.startsWith("READY ")) {
                    answers.add(value);
                } else {
                    trace.add(value);
                    report.accept(name + " " + value);
                }
            }
        } catch (IOException ended) {
            report.accept(name + " STREAM_END");
        } finally {
            answers.add("EXIT");
        }
    }

    private String receive(long seconds) throws InterruptedException {
        String answer = answers.poll(seconds, TimeUnit.SECONDS);
        if (answer == null || answer.equals("EXIT") || answer.startsWith("ERROR")) {
            synchronized (errors) {
                throw new IllegalStateException("child " + name + " " + answer + " " + errors);
            }
        }
        return answer;
    }

    String command(String text) throws InterruptedException {
        commands.println(text);
        return receive(40).substring(3);
    }

    boolean has(String event) {
        return trace.stream().anyMatch(item -> item.startsWith(event));
    }

    void await(String prefix) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!has(prefix) && System.nanoTime() < end && !has("INVALID")) Thread.sleep(5);
        check(has(prefix) && !has("INVALID"), "barrier: " + prefix);
    }

    boolean ready(DrainTestRouter router, String canaryPath) {
        return process.isAlive() && router.ready(management, "/actuator/health/readiness")
                && router.ready(http, canaryPath);
    }

    void stop(boolean forced) throws InterruptedException {
        check(process.isAlive(), "unexpected child exit");
        long start = System.nanoTime();
        report.accept(name + (forced ? " KILL" : " TERM"));
        check(forced ? process.toHandle().destroyForcibly() : process.toHandle().destroy(), "signal");
        check(process.waitFor(45, TimeUnit.SECONDS), "shutdown timeout");
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        report.accept(name + " EXIT " + process.exitValue() + " " + millis);
        if (!forced) {
            check((process.exitValue() == 143 || process.exitValue() == 0) && millis <= 45000, "graceful shutdown");
        }
    }

    @Override
    public void close() {
        commands.close();
        try {
            if (!process.waitFor(45, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("child cleanup timeout");
            }
        } catch (InterruptedException interrupted) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}
