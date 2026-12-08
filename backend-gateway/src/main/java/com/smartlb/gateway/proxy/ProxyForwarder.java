package com.smartlb.gateway.proxy;

import com.smartlb.gateway.security.BackendUrlPolicy;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * One HTTP forward of a client request to one backend, over a shared JDK {@link HttpClient} (HTTP/1.1, no
 * redirect following: redirects go back to the browser as-is). The response body is returned as a stream so large
 * pages are not buffered; the caller decides from the status line whether to retry before reading it.
 */
@Component
public class ProxyForwarder {

    /** Hop-by-hop headers (RFC 9110 §7.6.1) plus those the JDK client sets itself. Lower-case. */
    static final Set<String> HOP_BY_HOP = Set.of(
            "connection", "keep-alive", "proxy-connection", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "http2-settings",
            "host", "content-length", "expect");

    /** Set by the proxy itself, never copied from the client. */
    private static final Set<String> REPLACED = Set.of("x-forwarded-for", "x-forwarded-host", "x-forwarded-proto");

    /** A forward refused by {@link BackendUrlPolicy}; handled like a connection failure (passive failure + retry). */
    public static final class BlockedBackendException extends IOException {
        public BlockedBackendException(String message) {
            super(message);
        }
    }

    private final HttpClient client;
    private final ProxyProperties props;
    private final BackendUrlPolicy urlPolicy;

    public ProxyForwarder(ProxyProperties props, BackendUrlPolicy urlPolicy) {
        this.props = props;
        this.urlPolicy = urlPolicy;
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(props.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** What the client sent, captured once so it can be replayed on the retry server. */
    public record ForwardRequest(String method, String pathAndQuery, Map<String, List<String>> headers, byte[] body,
                                 String clientIp, String originalHost, String proto) {
    }

    /** Either a backend response (any status) or the I/O failure that prevented one. */
    public record Attempt(RouteTarget target, HttpResponse<InputStream> response, Exception error) {

        public boolean timedOut() {
            return error instanceof HttpTimeoutException;
        }

        /** Connection error, timeout, or a 502/503/504 answer. */
        public boolean isFailure(Set<Integer> retryStatuses) {
            return error != null || retryStatuses.contains(response.statusCode());
        }

        public String describe() {
            return error != null ? error.getClass().getSimpleName() + (error.getMessage() == null ? ""
                    : ": " + error.getMessage()) : "HTTP " + response.statusCode();
        }

        /** Releases the connection of a response that will not be sent to the client. */
        public void discard() {
            if (response != null) {
                try {
                    response.body().close();
                } catch (IOException ignored) {
                    // nothing to release
                }
            }
        }
    }

    public Attempt forward(RouteTarget target, ForwardRequest req) {
        var blocked = urlPolicy.violation(target.baseUrl());
        if (blocked.isPresent()) {
            return new Attempt(target, null, new BlockedBackendException("baseUrl " + blocked.get()));
        }
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(target.baseUrl() + req.pathAndQuery()))
                    .timeout(props.readTimeout())
                    .method(req.method(), req.body().length == 0
                            ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofByteArray(req.body()));

            forwardableRequestHeaders(req.headers()).forEach((name, values) -> {
                for (String v : values) {
                    try {
                        b.header(name, v);
                    } catch (IllegalArgumentException restrictedOrInvalid) {
                        // e.g. a header the JDK client manages itself: drop it rather than fail the request
                    }
                }
            });

            String priorXff = first(req.headers(), "x-forwarded-for");
            b.header("X-Forwarded-For", priorXff == null || priorXff.isBlank()
                    ? req.clientIp() : priorXff + ", " + req.clientIp());
            if (req.originalHost() != null) {
                b.header("X-Forwarded-Host", req.originalHost());
            }
            b.header("X-Forwarded-Proto", req.proto());

            return new Attempt(target, client.send(b.build(), HttpResponse.BodyHandlers.ofInputStream()), null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Attempt(target, null, e);
        } catch (IOException | RuntimeException e) {
            return new Attempt(target, null, e);
        }
    }

    /**
     * Client headers that may be sent on to the backend: drops hop-by-hop headers (including
     * {@code Connection}, {@code Keep-Alive}, {@code Transfer-Encoding}, {@code Proxy-Authorization}), any header
     * the client listed in {@code Connection}, and the {@code X-Forwarded-*} headers the proxy sets itself.
     */
    static Map<String, List<String>> forwardableRequestHeaders(Map<String, List<String>> headers) {
        Set<String> tokens = connectionTokens(headers);
        Map<String, List<String>> out = new LinkedHashMap<>();
        headers.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!HOP_BY_HOP.contains(lower) && !REPLACED.contains(lower) && !tokens.contains(lower)) {
                out.put(name, values);
            }
        });
        return out;
    }

    /**
     * Backend response headers that may be copied to the client: drops hop-by-hop headers and anything the backend
     * listed in {@code Connection}, HTTP/2 pseudo-headers, and {@code X-SmartLB-*} (set by the proxy). Because
     * {@code Transfer-Encoding} and {@code Content-Length} are never copied verbatim, the servlet container frames
     * the body itself and a chunked backend response can never conflict with a declared length.
     */
    static Map<String, List<String>> forwardableResponseHeaders(Map<String, List<String>> headers) {
        Set<String> tokens = connectionTokens(headers);
        Map<String, List<String>> out = new LinkedHashMap<>();
        headers.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!lower.startsWith(":") && !HOP_BY_HOP.contains(lower) && !tokens.contains(lower)
                    && !lower.startsWith("x-smartlb-")) {
                out.put(name, values);
            }
        });
        return out;
    }

    private static Set<String> connectionTokens(Map<String, List<String>> headers) {
        Set<String> tokens = new java.util.HashSet<>();
        for (var e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase("connection")) {
                for (String v : e.getValue()) {
                    for (String t : v.toLowerCase(Locale.ROOT).split(",")) {
                        if (!t.isBlank()) {
                            tokens.add(t.trim());
                        }
                    }
                }
            }
        }
        return tokens;
    }

    private static String first(Map<String, List<String>> headers, String lowerName) {
        for (var e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase(lowerName) && !e.getValue().isEmpty()) {
                return e.getValue().get(0);
            }
        }
        return null;
    }
}
