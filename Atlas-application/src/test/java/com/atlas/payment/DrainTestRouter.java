package com.atlas.payment;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;

/** 각 요청마다 세대를 다시 선택한다. 대상 결정과 수신 제외는 같은 임계 구역, HTTP 대기는 그 밖이다. */
final class DrainTestRouter implements AutoCloseable {
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final OkHttpClient upstream = client();
    private final OkHttpClient downstream = client();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private final Consumer<String> events;
    private Target target;
    private int generation;

    record Target(int port, int generation) { }
    record Reply(int status, String body) { }

    DrainTestRouter(Consumer<String> events) throws IOException {
        this.events = events;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
        server.setExecutor(executor);
        server.createContext("/api/checkouts/", this::dispatch);
        server.start();
    }

    private static OkHttpClient client() {
        return new OkHttpClient.Builder().retryOnConnectionFailure(false)
                .followRedirects(false).followSslRedirects(false)
                .proxy(Proxy.NO_PROXY).callTimeout(Duration.ofSeconds(50)).build();
    }

    synchronized void switchTo(int port) {
        if (port < 1 || port > 65535) throw new IllegalArgumentException("port");
        target = new Target(port, ++generation);
        events.accept("ROUTE " + port + " " + generation);
    }

    private synchronized Target assign(String seq) {
        events.accept("ASSIGN " + seq + " " + target.port() + " " + target.generation());
        return target;
    }

    private void dispatch(HttpExchange exchange) throws IOException {
        try (exchange) {
            String seq = exchange.getRequestHeaders().getFirst("X-Drain-Seq");
            if (seq == null || !seq.matches("p[0-9]+")) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            Target selected = assign(seq);
            Request.Builder forward = new Request.Builder()
                    .url("http://127.0.0.1:" + selected.port() + exchange.getRequestURI().getRawPath()
                            + (exchange.getRequestURI().getRawQuery() == null ? "" : "?" + exchange.getRequestURI().getRawQuery()));
            for (String key : List.of("X-Drain-Seq", "Authorization", "Idempotency-Key", "Content-Type")) {
                String value = exchange.getRequestHeaders().getFirst(key);
                if (value != null) forward.header(key, value);
            }
            if ("POST".equals(exchange.getRequestMethod())) {
                forward.post(RequestBody.create(exchange.getRequestBody().readAllBytes(), null));
            } else if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            try (var reply = upstream.newCall(forward.build()).execute()) {
                byte[] body = reply.body().bytes();
                String requestId = reply.header("X-Request-ID");
                events.accept("UPSTREAM " + seq + " " + requestId + " " + reply.code());
                exchange.sendResponseHeaders(reply.code(), body.length);
                exchange.getResponseBody().write(body);
            } catch (IOException failure) {
                events.accept("DISCONNECT " + seq);
                throw failure;
            }
        }
    }

    Reply call(String path, String token, boolean post, boolean fresh) throws IOException {
        String seq = "p" + SEQUENCE.incrementAndGet();
        Request.Builder request = new Request.Builder().url("http://127.0.0.1:" + server.getAddress().getPort() + path)
                .header("X-Drain-Seq", seq).header("Authorization", "Bearer " + token);
        if (post) request.post(RequestBody.create(new byte[0], null)).header("Idempotency-Key", "drain-" + seq);
        if (fresh) request.header("Connection", "close");
        try (var response = downstream.newCall(request.build()).execute()) {
            String body = new String(response.body().bytes(), StandardCharsets.UTF_8);
            events.accept("RECEIVED " + seq + " " + response.code());
            return new Reply(response.code(), body);
        }
    }

    boolean ready(int port, String path) {
        Request req = new Request.Builder().url("http://127.0.0.1:" + port + path).build();
        try (var response = upstream.newCall(req).execute()) {
            return response.isSuccessful() && response.body().bytes().length > 0;
        } catch (IOException unavailable) {
            return false;
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.close();
        downstream.connectionPool().evictAll();
        upstream.connectionPool().evictAll();
    }
}
