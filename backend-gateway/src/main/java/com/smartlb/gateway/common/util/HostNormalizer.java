package com.smartlb.gateway.common.util;

import com.smartlb.gateway.common.exception.BadRequestException;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Turns user input such as {@code "HTTPS://Sample-CLG.local:8080/home"} into the canonical
 * {@code Host}-header form {@code "sample-clg.local"} that the reverse proxy matches against.
 */
public final class HostNormalizer {

    private static final Pattern LABEL = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$");

    private HostNormalizer() {
    }

    /** @throws BadRequestException (field {@code field}) if no valid host name remains after normalization */
    public static String normalize(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new BadRequestException(field, "must not be blank");
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);

        int schemeEnd = s.indexOf("://");
        if (schemeEnd >= 0) {
            s = s.substring(schemeEnd + 3);
        }
        int pathStart = indexOfAny(s, '/', '?', '#');
        if (pathStart >= 0) {
            s = s.substring(0, pathStart);
        }
        int at = s.lastIndexOf('@');
        if (at >= 0) {
            s = s.substring(at + 1);
        }
        int colon = s.indexOf(':');
        if (colon >= 0) {
            s = s.substring(0, colon);
        }
        while (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }

        if (s.isEmpty() || s.length() > 253) {
            throw new BadRequestException(field, "must be a valid host name, e.g. sample-clg.local");
        }
        for (String label : s.split("\\.", -1)) {
            if (!LABEL.matcher(label).matches()) {
                throw new BadRequestException(field,
                        "must be a valid host name (letters, digits, '-' and '.'), e.g. sample-clg.local");
            }
        }
        return s;
    }

    private static int indexOfAny(String s, char... chars) {
        int min = -1;
        for (char c : chars) {
            int i = s.indexOf(c);
            if (i >= 0 && (min < 0 || i < min)) {
                min = i;
            }
        }
        return min;
    }
}
