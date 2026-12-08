package com.smartlb.gateway.common.exception;

import org.springframework.http.HttpStatus;

/**
 * 404. Also used for resources that exist but belong to another tenant, so IDs cannot be enumerated.
 */
public class NotFoundException extends ApiException {
    public NotFoundException(String message) {
        super(HttpStatus.NOT_FOUND, message);
    }
}
