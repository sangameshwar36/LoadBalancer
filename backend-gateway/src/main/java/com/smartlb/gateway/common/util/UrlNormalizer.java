package com.smartlb.gateway.common.util;

import com.smartlb.gateway.common.exception.BadRequestException;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * Canonicalizes backend base URLs so duplicates are detected reliably:
 * lower-case scheme and host, default port removed, no trailing slash, no query/fragment/credentials.
 * {@code "HTTP://127.0.0.1:9001/"} becomes {@code "http://127.0.0.1:9001"}.
 */
public final class UrlNormalizer {

    private UrlNormalizer() {
    }

    public static String normalizeBaseUrl(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new BadRequestException(field, "must not be blank");
        }
        URI uri;
        try {
            uri = new URI(raw.trim());
        } catch (URISyntaxException e) {
            throw new BadRequestException(field, "must be a valid http:// or https:// URL");
        }

        String scheme = uri.getScheme() == null ? null : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new BadRequestException(field, "must be an absolute http:// or https:// URL");
        }
        if (uri.getHost() == null) {
            throw new BadRequestException(field, "must contain a valid host, e.g. http://127.0.0.1:9001");
        }
        if (uri.getRawUserInfo() != null) {
            throw new BadRequestException(field, "must not contain credentials");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new BadRequestException(field, "must not contain a query string or fragment");
        }

        int port = uri.getPort();
        if (port == 0 || port > 65535) {
            throw new BadRequestException(field, "port must be between 1 and 65535");
        }
        boolean defaultPort = port == -1
                || ("http".equals(scheme) && port == 80)
                || ("https".equals(scheme) && port == 443);

        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }

        String result = scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT)
                + (defaultPort ? "" : ":" + port) + path;
        if (result.length() > 2048) {
            throw new BadRequestException(field, "must be at most 2048 characters");
        }
        return result;
    }

    /** Endpoint paths such as {@code /health}; {@code null}/blank falls back to {@code defaultPath}. */
    public static String normalizePath(String raw, String defaultPath) {
        if (raw == null || raw.isBlank()) {
            return defaultPath;
        }
        String p = raw.trim();
        return p.startsWith("/") ? p : "/" + p;
    }
}
