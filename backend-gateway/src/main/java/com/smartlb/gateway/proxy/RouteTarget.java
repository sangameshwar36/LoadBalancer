package com.smartlb.gateway.proxy;

import com.smartlb.gateway.domain.ServerStatus;

import java.util.UUID;

/** Detached view of one routable backend, taken when the request's Host header is resolved. */
public record RouteTarget(UUID serverId, String serverName, String baseUrl, ServerStatus status, double aiScore) {
}
