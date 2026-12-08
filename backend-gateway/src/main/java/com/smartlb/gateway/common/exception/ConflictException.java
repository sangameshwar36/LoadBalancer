package com.smartlb.gateway.common.exception;

import org.springframework.http.HttpStatus;

import java.util.Map;

public class ConflictException extends ApiException {
    public ConflictException(String message) {
        super(HttpStatus.CONFLICT, message);
    }

    public ConflictException(String field, String message) {
        super(HttpStatus.CONFLICT, message, Map.of(field, message));
    }
}
