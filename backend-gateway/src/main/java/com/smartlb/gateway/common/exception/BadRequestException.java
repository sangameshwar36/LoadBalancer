package com.smartlb.gateway.common.exception;

import org.springframework.http.HttpStatus;

import java.util.Map;

/** A semantic validation failure on a single request field (400, reported like bean-validation errors). */
public class BadRequestException extends ApiException {
    public BadRequestException(String field, String message) {
        super(HttpStatus.BAD_REQUEST, "Validation failed", Map.of(field, message));
    }
}
