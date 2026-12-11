package com.smartlb.gateway.ratelimit;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Finds the client a request should be rate limited as, without trusting a spoofable {@code X-Forwarded-For}:
 * <ol>
 *   <li>start from the TCP peer ({@code request.getRemoteAddr()});</li>
 *   <li>only if that peer is a configured trusted proxy, walk {@code X-Forwarded-For} from the right (the entries
 *       appended by our own proxies) and stop at the first address that is not a trusted proxy;</li>
 *   <li>a malformed entry stops the walk at the last good address, so garbage cannot pick the key.</li>
 * </ol>
 * Anything a client writes to the left of the first untrusted hop is never looked at. Only IP literals are parsed:
 * no entry ever causes a DNS lookup. IPv6 clients are keyed by their /64, since one subscriber usually owns a whole
 * /64 and could otherwise rotate addresses to get fresh buckets.
 */
@Component
public class ClientIpResolver {

    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    private static final Pattern IPV6 = Pattern.compile("^[0-9A-Fa-f:.]+$");
    private static final int MAX_HOPS = 32;

    private final List<Cidr> trusted;

    @Autowired
    public ClientIpResolver(RateLimitProperties props) {
        this(props.trustedProxies());
    }

    public ClientIpResolver(List<String> trustedProxies) {
        List<Cidr> list = new ArrayList<>();
        for (String s : trustedProxies == null ? List.<String>of() : trustedProxies) {
            if (s != null && !s.isBlank()) {
                list.add(Cidr.parse(s.trim()));
            }
        }
        this.trusted = List.copyOf(list);
    }

    /**
     * @param remoteAddr     the TCP peer
     * @param forwardedFor   every {@code X-Forwarded-For} header value, in order
     * @return the rate-limit key of the client: an IPv4 address, an IPv6 /64, or the raw peer if it is not an IP
     */
    public String clientKey(String remoteAddr, List<String> forwardedFor) {
        InetAddress peer = parseLiteral(remoteAddr);
        if (peer == null) {
            return remoteAddr == null ? "unknown" : remoteAddr;
        }
        return key(resolve(peer, forwardedFor));
    }

    InetAddress resolve(InetAddress peer, List<String> forwardedFor) {
        if (trusted.isEmpty() || !isTrusted(peer) || forwardedFor == null || forwardedFor.isEmpty()) {
            return peer;
        }
        List<String> hops = new ArrayList<>();
        for (String header : forwardedFor) {
            if (header != null) {
                Collections.addAll(hops, header.split(","));
            }
        }
        InetAddress client = peer;
        for (int i = hops.size() - 1, seen = 0; i >= 0 && seen < MAX_HOPS; i--, seen++) {
            InetAddress hop = parseLiteral(hops.get(i));
            if (hop == null) {
                return client;
            }
            client = hop;
            if (!isTrusted(hop)) {
                return hop;
            }
        }
        return client; // every hop is one of our proxies: the leftmost is the best we know
    }

    private boolean isTrusted(InetAddress a) {
        for (Cidr c : trusted) {
            if (c.contains(a)) {
                return true;
            }
        }
        return false;
    }

    static String key(InetAddress a) {
        if (a instanceof Inet6Address) {
            byte[] b = a.getAddress();
            return String.format("%02x%02x:%02x%02x:%02x%02x:%02x%02x::/64",
                    b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]);
        }
        return a.getHostAddress();
    }

    /**
     * Parses an IP literal: {@code 1.2.3.4}, {@code 1.2.3.4:port}, {@code ::1}, {@code [::1]:port}, {@code fe80::1%en0}.
     *
     * @return null for anything else (host names included; never resolved)
     */
    static InetAddress parseLiteral(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            if (end < 0) {
                return null;
            }
            s = s.substring(1, end);
        } else if (s.indexOf(':') > 0 && s.indexOf(':') == s.lastIndexOf(':') && s.indexOf('.') > 0) {
            s = s.substring(0, s.indexOf(':')); // IPv4 with port
        }
        int zone = s.indexOf('%');
        if (zone >= 0) {
            s = s.substring(0, zone);
        }
        try {
            if (IPV4.matcher(s).matches()) {
                String[] parts = s.split("\\.");
                byte[] bytes = new byte[4];
                for (int i = 0; i < 4; i++) {
                    int v = Integer.parseInt(parts[i]);
                    if (v > 255) {
                        return null;
                    }
                    bytes[i] = (byte) v;
                }
                return InetAddress.getByAddress(bytes);
            }
            if (s.indexOf(':') >= 0 && IPV6.matcher(s).matches()) {
                return InetAddress.getByName(s); // contains ':' -> parsed as an IPv6 literal, never looked up
            }
        } catch (UnknownHostException | NumberFormatException e) {
            return null;
        }
        return null;
    }

    /** An address block such as {@code 10.0.0.0/8}, {@code fd00::/8} or a single address. */
    record Cidr(byte[] network, int prefix) {

        static Cidr parse(String s) {
            int slash = s.indexOf('/');
            InetAddress a = parseLiteral(slash < 0 ? s : s.substring(0, slash));
            if (a == null) {
                throw new IllegalArgumentException("smartlb.rate-limit.trusted-proxies: not an IP or CIDR: " + s);
            }
            int bits = a.getAddress().length * 8;
            int prefix;
            try {
                prefix = slash < 0 ? bits : Integer.parseInt(s.substring(slash + 1));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("smartlb.rate-limit.trusted-proxies: bad prefix in " + s);
            }
            if (prefix < 0 || prefix > bits) {
                throw new IllegalArgumentException("smartlb.rate-limit.trusted-proxies: bad prefix in " + s);
            }
            return new Cidr(a.getAddress(), prefix);
        }

        boolean contains(InetAddress a) {
            byte[] b = a.getAddress();
            if (b.length != network.length) {
                return false; // Java already maps ::ffff:a.b.c.d to Inet4Address
            }
            int full = prefix / 8;
            for (int i = 0; i < full; i++) {
                if (b[i] != network[i]) {
                    return false;
                }
            }
            int rest = prefix % 8;
            if (rest == 0) {
                return true;
            }
            int mask = 0xFF << (8 - rest) & 0xFF;
            return (b[full] & mask) == (network[full] & mask);
        }
    }
}
