package com.smartlb.gateway.proxy;

import lombok.Getter;
import org.springframework.http.HttpStatus;

/** The proxy answers the client itself (JSON error body) instead of forwarding. */
@Getter
public class ProxyRejectedException extends RuntimeException {

    private final HttpStatus status;

    public ProxyRejectedException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }
}
