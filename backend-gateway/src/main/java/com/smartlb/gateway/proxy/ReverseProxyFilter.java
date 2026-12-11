package com.smartlb.gateway.proxy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartlb.gateway.common.exception.ApiError;
import com.smartlb.gateway.monitoring.MetricCollectionCoordinator;
import com.smartlb.gateway.proxy.ProxyForwarder.Attempt;
import com.smartlb.gateway.proxy.ProxyForwarder.ForwardRequest;
import com.smartlb.gateway.ratelimit.ClientIpResolver;
import com.smartlb.gateway.ratelimit.RateLimiterService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The Host-header reverse proxy. Every request whose path is not a management path ({@code /api/**},
 * {@code /actuator/**}, {@code /h2-console/**}) is end-user traffic for a customer website:
 * <ol>
 *   <li>resolve the active website from the {@code Host} header (port stripped, lower-cased), else JSON 404;</li>
 *   <li>apply the website's rate limits (per client IP, then website-wide), else JSON 429 with {@code Retry-After}
 *       and {@code X-RateLimit-*}; refused requests are never read, forwarded or retried;</li>
 *   <li>pick a backend with the website's strategy ({@link ProxyRoutingService}), else JSON 503;</li>
 *   <li>forward method, path, query, headers and body, adding {@code X-Forwarded-*};</li>
 *   <li>on a connection error, timeout or 502/503/504: mark a passive failure on that backend and retry once on
 *       the next-best backend before answering (a backend's 429 is never retried: see {@link ProxyProperties});</li>
 *   <li>stream the backend's response back with {@code X-SmartLB-*} observability headers.</li>
 * </ol>
 * Implemented as a servlet filter registered ahead of Spring Security and Spring MVC
 * ({@link ProxyConfig}), so proxied traffic needs no JWT, its body is never parsed, and the management API keeps
 * its normal routing (including 405s).
 */
@Slf4j
public class ReverseProxyFilter extends OncePerRequestFilter {

    public static final String HDR_WEBSITE = "X-SmartLB-Website";
    public static final String HDR_TARGET = "X-SmartLB-Target-Server";
    public static final String HDR_SCORE = "X-SmartLB-Server-Score";
    public static final String HDR_RETRIED = "X-SmartLB-Retried";
    public static final String HDR_RL_LIMIT = "X-RateLimit-Limit";
    public static final String HDR_RL_REMAINING = "X-RateLimit-Remaining";
    /** Seconds until the bucket is full again (delta seconds, not an epoch time). */
    public static final String HDR_RL_RESET = "X-RateLimit-Reset";
    public static final String HDR_RL_SCOPE = "X-SmartLB-RateLimit-Scope";
    private static final String RATE_LIMIT_ATTR = ReverseProxyFilter.class.getName() + ".rateLimit";

    static final List<String> MANAGEMENT_PREFIXES = List.of("/api", "/actuator", "/h2-console");
    static final Set<String> PROXIED_METHODS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS");

    private final ProxyRoutingService routing;
    private final ProxyForwarder forwarder;
    private final TrafficStatsService traffic;
    private final MetricCollectionCoordinator coordinator;
    private final ProxyProperties props;
    private final ObjectMapper json;
    private final RateLimiterService rateLimiter;
    private final ClientIpResolver clientIp;

    public ReverseProxyFilter(ProxyRoutingService routing, ProxyForwarder forwarder, TrafficStatsService traffic,
                              MetricCollectionCoordinator coordinator, ProxyProperties props, ObjectMapper json,
                              RateLimiterService rateLimiter, ClientIpResolver clientIp) {
        this.rateLimiter = rateLimiter;
        this.clientIp = clientIp;
        this.routing = routing;
        this.forwarder = forwarder;
        this.traffic = traffic;
        this.coordinator = coordinator;
        this.props = props;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!PROXIED_METHODS.contains(request.getMethod())) {
            return true;
        }
        String path = pathWithinApp(request);
        for (String prefix : MANAGEMENT_PREFIXES) {
            if (path.equals(prefix) || path.startsWith(prefix + "/")) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        ResolvedRoute route;
        try {
            route = routing.resolve(request.getHeader("Host"));
        } catch (ProxyRejectedException e) {
            writeError(request, response, e.getStatus(), e.getMessage(), null);
            return;
        }

        TrafficStatsService.WebsiteTraffic stats = traffic.website(route.websiteId());
        stats.total.increment();

        if (!route.rateLimit().isEmpty()) {
            String client = clientIp.clientKey(request.getRemoteAddr(),
                    Collections.list(request.getHeaders("X-Forwarded-For")));
            RateLimiterService.Decision decision = rateLimiter.tryAcquire(route.websiteId(), route.rateLimit(), client);
            if (decision != null) {
                request.setAttribute(RATE_LIMIT_ATTR, decision);
                if (!decision.allowed()) {
                    stats.rejectedRateLimited.increment();
                    log.debug("Rate limited {} {} for {} ({} limit, client {})", request.getMethod(),
                            request.getRequestURI(), route.websiteName(), decision.scope(), client);
                    response.setHeader("Retry-After", Long.toString(decision.retryAfterSeconds()));
                    writeError(request, response, HttpStatus.TOO_MANY_REQUESTS,
                            decision.scope() == RateLimiterService.Scope.CLIENT
                                    ? "Too many requests from this client: retry after "
                                    + decision.retryAfterSeconds() + "s"
                                    : "Too many requests to this website: retry after "
                                    + decision.retryAfterSeconds() + "s", route);
                    return;
                }
            }
        }

        if (route.candidates().isEmpty()) {
            stats.failed.increment();
            writeError(request, response, HttpStatus.SERVICE_UNAVAILABLE, "No healthy backend servers available",
                    route);
            return;
        }

        byte[] body;
        try {
            body = readBody(request);
        } catch (ProxyRejectedException e) {
            stats.successful.increment(); // a client error, not a backend failure
            writeError(request, response, e.getStatus(), e.getMessage(), route);
            return;
        }
        ForwardRequest fwd = new ForwardRequest(request.getMethod(), pathAndQuery(request), headers(request), body,
                request.getRemoteAddr(), request.getHeader("Host"), request.getScheme());

        coordinator.recordRoutedRequest(route.websiteId());

        RouteTarget primary = routing.selectPrimary(route);
        List<RouteTarget> tried = new ArrayList<>(2); // in-flight bookkeeping for graceful draining
        try {
            Attempt attempt = send(primary, fwd, stats, tried);
            boolean retried = false;
            if (attempt.isFailure(props.retryStatuses())) {
                onFailure(attempt, stats);
                Optional<RouteTarget> next = routing.selectRetry(route, primary);
                if (next.isPresent()) {
                    log.debug("Retrying {} {} for {} on {} after {} from {}", fwd.method(), fwd.pathAndQuery(),
                            route.websiteName(), next.get().serverName(), attempt.describe(), primary.serverName());
                    attempt.discard();
                    retried = true;
                    stats.retried.increment();
                    attempt = send(next.get(), fwd, stats, tried);
                    if (attempt.isFailure(props.retryStatuses())) {
                        onFailure(attempt, stats);
                    }
                }
            }
            writeAttempt(request, response, route, attempt, retried, stats);
        } finally {
            tried.forEach(t -> stats.server(t.serverId()).inFlight.decrementAndGet());
        }
    }

    // ------------------------------------------------------------------ forwarding

    private Attempt send(RouteTarget target, ForwardRequest fwd, TrafficStatsService.WebsiteTraffic stats,
                         List<RouteTarget> tried) {
        TrafficStatsService.ServerTraffic st = stats.server(target.serverId());
        st.routed.increment();
        st.inFlight.incrementAndGet();
        tried.add(target);
        return forwarder.forward(target, fwd);
    }

    private void onFailure(Attempt attempt, TrafficStatsService.WebsiteTraffic stats) {
        stats.server(attempt.target().serverId()).failures.increment();
        routing.recordPassiveFailure(attempt.target(), attempt.describe());
    }

    private void writeAttempt(HttpServletRequest request, HttpServletResponse response, ResolvedRoute route,
                              Attempt attempt, boolean retried, TrafficStatsService.WebsiteTraffic stats)
            throws IOException {
        if (attempt.response() == null) {
            stats.failed.increment();
            HttpStatus status = attempt.timedOut() ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.BAD_GATEWAY;
            String msg = attempt.timedOut() ? "Backend server timed out" : "Backend server unavailable";
            setObservabilityHeaders(response, route, attempt.target(), retried);
            writeError(request, response, status, msg, null);
            return;
        }

        HttpResponse<InputStream> upstream = attempt.response();
        int status = upstream.statusCode();
        (status < 500 ? stats.successful : stats.failed).increment();

        response.setStatus(status);
        ProxyForwarder.forwardableResponseHeaders(upstream.headers().map())
                .forEach((name, values) -> values.forEach(v -> response.addHeader(name, v)));
        boolean chunked = upstream.headers().firstValue("transfer-encoding").isPresent();
        if (!chunked) { // with Transfer-Encoding a Content-Length must be ignored (RFC 9112 §6.3)
            upstream.headers().firstValueAsLong("content-length").ifPresent(response::setContentLengthLong);
        }
        setObservabilityHeaders(response, route, attempt.target(), retried);
        setRateLimitHeaders(request, response); // replaces any X-RateLimit-* the backend sent

        try (InputStream in = upstream.body()) {
            if ("HEAD".equals(request.getMethod())) {
                return;
            }
            OutputStream out = response.getOutputStream();
            in.transferTo(out);
            out.flush();
        } catch (IOException e) {
            // Client went away, or the backend broke off mid-body; headers are already sent, nothing to retry.
            log.debug("Proxy stream for {} {} aborted: {}", request.getMethod(), request.getRequestURI(),
                    e.toString());
        }
    }

    private static void setObservabilityHeaders(HttpServletResponse response, ResolvedRoute route,
                                                RouteTarget target, boolean retried) {
        response.setHeader(HDR_WEBSITE, route.websiteName());
        response.setHeader(HDR_TARGET, target.serverName());
        response.setHeader(HDR_SCORE, formatScore(target.aiScore()));
        if (retried) {
            response.setHeader(HDR_RETRIED, "true");
        }
    }

    private static void setRateLimitHeaders(HttpServletRequest request, HttpServletResponse response) {
        if (request.getAttribute(RATE_LIMIT_ATTR) instanceof RateLimiterService.Decision d) {
            response.setHeader(HDR_RL_LIMIT, Long.toString(d.limit()));
            response.setHeader(HDR_RL_REMAINING, Long.toString(d.remaining()));
            response.setHeader(HDR_RL_RESET, Long.toString(d.resetSeconds()));
            response.setHeader(HDR_RL_SCOPE, d.scope() == RateLimiterService.Scope.CLIENT ? "client" : "website");
        }
    }

    static String formatScore(double score) {
        return String.valueOf(Math.round(score * 100) / 100.0);
    }

    // ------------------------------------------------------------------ request capture

    private byte[] readBody(HttpServletRequest request) throws IOException {
        long declared = request.getContentLengthLong();
        if (declared > props.maxRequestBody()) {
            throw tooLarge();
        }
        try (InputStream in = request.getInputStream()) {
            byte[] data = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, props.maxRequestBody() + 1));
            if (data.length > props.maxRequestBody()) {
                throw tooLarge();
            }
            return data;
        }
    }

    private ProxyRejectedException tooLarge() {
        return new ProxyRejectedException(HttpStatus.PAYLOAD_TOO_LARGE,
                "Request body exceeds " + props.maxRequestBody() + " bytes");
    }

    private static Map<String, List<String>> headers(HttpServletRequest request) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String name : Collections.list(request.getHeaderNames())) {
            out.put(name, new ArrayList<>(Collections.list(request.getHeaders(name))));
        }
        return out;
    }

    private static String pathAndQuery(HttpServletRequest request) {
        String path = request.getRequestURI(); // raw (still percent-encoded), as the client sent it
        String q = request.getQueryString();
        return q == null ? path : path + "?" + q;
    }

    private static String pathWithinApp(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        return ctx != null && !ctx.isEmpty() && uri.startsWith(ctx) ? uri.substring(ctx.length()) : uri;
    }

    // ------------------------------------------------------------------ errors

    private void writeError(HttpServletRequest request, HttpServletResponse response, HttpStatus status,
                            String message, ResolvedRoute route) throws IOException {
        if (route != null && response.getHeader(HDR_WEBSITE) == null) {
            response.setHeader(HDR_WEBSITE, route.websiteName());
        }
        setRateLimitHeaders(request, response);
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        json.writeValue(response.getOutputStream(), ApiError.of(status, message, request.getRequestURI()));
    }
}
