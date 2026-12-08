package com.smartlb.gateway.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Minimal scriptable HTTP server for tests (JDK built-in, no extra dependency): per-path status, body,
 * delay or a dynamic responder, plus hit counters and captured request bodies.
 */
public final class FakeHttpServer implements AutoCloseable {

    public record Response(int status, String body, long delayMs) {
        public static Response json(String body) {
            return new Response(200, body, 0);
        }
    }

    static {
        // Without TCP_NODELAY the JDK server's separate header/body writes hit Nagle + delayed ACK (~40 ms/request).
        System.setProperty("sun.net.httpserver.nodelay", "true");
    }

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Map<String, Function<String, Response>> routes = new ConcurrentHashMap<>();
    private final Map<String, RawHandler> rawRoutes = new ConcurrentHashMap<>();

    /** Full control over one path's response (headers, chunked bodies...). */
    @FunctionalInterface
    public interface RawHandler {
        void handle(HttpExchange exchange) throws IOException;
    }
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
    private final Map<String, List<String>> bodies = new ConcurrentHashMap<>();
    private final Map<String, Captured> lastRequests = new ConcurrentHashMap<>();

    /** The last request received on a path: method, raw query and headers (names lower-cased). */
    public record Captured(String method, String query, Map<String, List<String>> headers, String body) {
        public String header(String name) {
            List<String> v = headers.get(name.toLowerCase(java.util.Locale.ROOT));
            return v == null || v.isEmpty() ? null : v.get(0);
        }
    }

    private FakeHttpServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    public static FakeHttpServer start() {
        try {
            return new FakeHttpServer();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A fake backend: healthy {@code /health} and the given {@code /metrics}. */
    public static FakeHttpServer backend(double cpu, double memory, double latencyMs, int active, double errorRate) {
        FakeHttpServer s = start();
        s.respond("/health", 200, "{\"status\":\"UP\"}");
        s.metrics(cpu, memory, latencyMs, active, errorRate);
        return s;
    }

    public FakeHttpServer metrics(double cpu, double memory, double latencyMs, int active, double errorRate) {
        return respond("/metrics", 200, String.format(java.util.Locale.ROOT,
                "{\"cpu_usage\":%s,\"memory_usage\":%s,\"response_time_ms\":%s,\"active_requests\":%d,\"error_rate\":%s}",
                cpu, memory, latencyMs, active, errorRate));
    }

    public FakeHttpServer respond(String path, int status, String body) {
        return respond(path, new Response(status, body, 0));
    }

    public FakeHttpServer respond(String path, Response response) {
        routes.put(path, req -> response);
        return this;
    }

    public FakeHttpServer respond(String path, Function<String, Response> responder) {
        routes.put(path, responder);
        return this;
    }

    public FakeHttpServer respondRaw(String path, RawHandler handler) {
        rawRoutes.put(path, handler);
        return this;
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public int hits(String path) {
        AtomicInteger n = hits.get(path);
        return n == null ? 0 : n.get();
    }

    public List<String> requestBodies(String path) {
        return bodies.getOrDefault(path, List.of());
    }

    public Captured lastRequest(String path) {
        return lastRequests.get(path);
    }

    /** Total requests on every path except /health and /metrics (i.e. proxied page traffic). */
    public int pageHits() {
        return hits.entrySet().stream()
                .filter(e -> !e.getKey().equals("/health") && !e.getKey().equals("/metrics"))
                .mapToInt(e -> e.getValue().get()).sum();
    }

    private void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        hits.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
        bodies.computeIfAbsent(path, k -> new CopyOnWriteArrayList<>()).add(body);
        Map<String, List<String>> headers = new java.util.HashMap<>();
        ex.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(java.util.Locale.ROOT), List.copyOf(v)));
        lastRequests.put(path, new Captured(ex.getRequestMethod(), ex.getRequestURI().getRawQuery(), headers, body));

        RawHandler raw = rawRoutes.get(path);
        if (raw != null) {
            try {
                raw.handle(ex);
            } finally {
                ex.close();
            }
            return;
        }
        Function<String, Response> route = routes.get(path);
        if (route == null) {
            route = routes.get("*"); // catch-all page handler
        }
        Response r = route == null ? new Response(404, "{}", 0) : route.apply(body);
        if (r.delayMs() > 0) {
            try {
                Thread.sleep(r.delayMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] out = r.body().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        try {
            ex.getResponseHeaders().add("X-Backend-Header", "kept");
            boolean head = "HEAD".equals(ex.getRequestMethod());
            ex.sendResponseHeaders(r.status(), head ? -1 : out.length);
            if (head) {
                return;
            }
            try (OutputStream os = ex.getResponseBody()) {
                os.write(out);
            }
        } catch (IOException ignored) {
            // client timed out and closed the connection
        } finally {
            ex.close();
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
