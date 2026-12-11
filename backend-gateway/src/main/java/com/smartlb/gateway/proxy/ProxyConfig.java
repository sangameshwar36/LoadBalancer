package com.smartlb.gateway.proxy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartlb.gateway.monitoring.MetricCollectionCoordinator;
import com.smartlb.gateway.ratelimit.ClientIpResolver;
import com.smartlb.gateway.ratelimit.RateLimiterService;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

@Configuration
public class ProxyConfig {

    /**
     * Runs before Spring Security (order -100) and before {@code FormContentFilter}, so proxied requests skip JWT
     * handling and their bodies reach the backend untouched.
     */
    public static final int FILTER_ORDER = Ordered.HIGHEST_PRECEDENCE + 50;

    @Bean
    FilterRegistrationBean<ReverseProxyFilter> reverseProxyFilter(ProxyRoutingService routing,
                                                                  ProxyForwarder forwarder,
                                                                  TrafficStatsService traffic,
                                                                  MetricCollectionCoordinator coordinator,
                                                                  ProxyProperties props, ObjectMapper json,
                                                                  RateLimiterService rateLimiter,
                                                                  ClientIpResolver clientIp) {
        var reg = new FilterRegistrationBean<>(new ReverseProxyFilter(routing, forwarder, traffic, coordinator,
                props, json, rateLimiter, clientIp));
        reg.setName("reverseProxyFilter");
        reg.setOrder(FILTER_ORDER);
        reg.addUrlPatterns("/*");
        return reg;
    }
}
