package com.smartlb.gateway.common.exception;

import lombok.Getter;
import org.springframework.http.HttpStatus;

import java.util.Map;

/** Base class for domain errors that map directly to an HTTP status. */
@Getter
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    /** Optional per-field details, rendered as {@code fieldErrors} in {@link ApiError}. */
    private final Map<String, String> fieldErrors;

    public ApiException(HttpStatus status, String message) {
        this(status, message, null);
    }

    public ApiException(HttpStatus status, String message, Map<String, String> fieldErrors) {
        super(message);
        this.status = status;
        this.fieldErrors = fieldErrors;
    }
}
