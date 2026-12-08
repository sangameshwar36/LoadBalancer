package com.smartlb.gateway.security;

import com.smartlb.gateway.common.exception.BadRequestException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Optional;

/**
 * SSRF guard for backend server URLs. A customer registers a {@code baseUrl}, and the gateway then sends requests
 * to it (health/metrics probes and proxied traffic), so without a check a tenant could make the gateway call
 * internal services or the cloud metadata endpoint.
 * <ul>
 *   <li><b>Always blocked:</b> {@code 169.254.0.0/16} (IPv4 link-local, includes the AWS/GCP/Azure metadata IP
 *       {@code 169.254.169.254}) and {@code fd00:ec2::254} (AWS IMDS over IPv6).</li>
 *   <li><b>Blocked when {@code allow-private-backends=false}:</b> loopback ({@code 127.0.0.0/8}, {@code ::1}),
 *       unspecified ({@code 0.0.0.0/8}, {@code ::}), link-local ({@code fe80::/10}), RFC-1918
 *       ({@code 10/8}, {@code 172.16/12}, {@code 192.168/16}) and IPv6 unique-local / site-local addresses.</li>
 * </ul>
 * Host names are resolved and <em>every</em> address is checked. The check runs at registration (400) and again
 * before every probe and forward, so a DNS record later re-pointed at a blocked address is still refused.
 * A name that does not resolve yet is accepted at registration; it simply fails health checks until it does.
 */
@Component
public class BackendUrlPolicy {

    /** Resolves a host to its addresses; replaceable in tests. */
    @FunctionalInterface
    public interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private static final byte[] AWS_IMDS_V6 = parse("fd00:ec2::254").getAddress();

    private final boolean allowPrivate;
    private final Resolver resolver;

    @Autowired
    public BackendUrlPolicy(BackendSecurityProperties props) {
        this(props.allowPrivateBackends(), InetAddress::getAllByName);
    }

    public BackendUrlPolicy(boolean allowPrivate, Resolver resolver) {
        this.allowPrivate = allowPrivate;
        this.resolver = resolver;
    }

    public boolean allowsPrivateBackends() {
        return allowPrivate;
    }

    /** Throws a field-level {@code 400 Bad Request} if {@code baseUrl} points at a blocked address. */
    public void validate(String baseUrl, String field) {
        violation(baseUrl).ifPresent(reason -> {
            throw new BadRequestException(field, reason);
        });
    }

    /** Why {@code baseUrl} is refused, or empty if it may be called. Never throws. */
    public Optional<String> violation(String baseUrl) {
        String host;
        try {
            host = URI.create(baseUrl).getHost();
        } catch (IllegalArgumentException e) {
            return Optional.of("must be a valid URL");
        }
        if (host == null) {
            return Optional.of("must contain a host");
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(host);
        } catch (UnknownHostException | SecurityException e) {
            return Optional.empty(); // not resolvable (yet): nothing to connect to, re-checked before every call
        }
        for (InetAddress address : addresses) {
            Optional<String> v = violation(address);
            if (v.isPresent()) {
                return v;
            }
        }
        return Optional.empty();
    }

    /** Why {@code address} is refused, or empty if it may be called. */
    public Optional<String> violation(InetAddress address) {
        InetAddress a = unwrapIpv4(address);
        if (isMetadata(a)) {
            return Optional.of("must not point at a cloud metadata address (" + a.getHostAddress() + ")");
        }
        if (!allowPrivate && isPrivate(a)) {
            return Optional.of("must not point at a loopback, link-local or private network address ("
                    + a.getHostAddress() + "); set smartlb.security.allow-private-backends=true to allow it");
        }
        return Optional.empty();
    }

    static boolean isMetadata(InetAddress a) {
        if (a instanceof Inet4Address) {
            byte[] b = a.getAddress();
            return (b[0] & 0xff) == 169 && (b[1] & 0xff) == 254;
        }
        return Arrays.equals(a.getAddress(), AWS_IMDS_V6);
    }

    static boolean isPrivate(InetAddress a) {
        if (a.isLoopbackAddress() || a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()) {
            return true; // 127/8, ::1, 0.0.0.0, ::, 169.254/16, fe80::/10, 10/8, 172.16/12, 192.168/16, fec0::/10
        }
        byte[] b = a.getAddress();
        if (a instanceof Inet4Address) {
            return (b[0] & 0xff) == 0; // 0.0.0.0/8 "this network"
        }
        return (b[0] & 0xfe) == 0xfc; // fc00::/7 unique local
    }

    /** IPv4-compatible ({@code ::a.b.c.d}) and IPv4-mapped IPv6 addresses are judged as their IPv4 address. */
    private static InetAddress unwrapIpv4(InetAddress a) {
        if (!(a instanceof Inet6Address)) {
            return a;
        }
        byte[] b = a.getAddress();
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return a;
            }
        }
        boolean mapped = (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
        boolean compat = b[10] == 0 && b[11] == 0 && !(b[12] == 0 && b[13] == 0 && b[14] == 0 && (b[15] & 0xfe) == 0);
        if (!mapped && !compat) {
            return a; // includes :: and ::1
        }
        try {
            return InetAddress.getByAddress(Arrays.copyOfRange(b, 12, 16));
        } catch (UnknownHostException e) {
            return a;
        }
    }

    private static InetAddress parse(String literal) {
        try {
            return InetAddress.getByName(literal);
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }
}
