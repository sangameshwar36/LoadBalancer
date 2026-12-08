package com.smartlb.gateway.security;

import com.smartlb.gateway.common.exception.BadRequestException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BackendUrlPolicyTest {

    /** Fake DNS so host-name cases never touch the network. Unknown names fall back to IP-literal parsing. */
    private static final Map<String, String[]> DNS = Map.of(
            "metadata.google.internal", new String[]{"169.254.169.254"},
            "localhost", new String[]{"127.0.0.1", "::1"},
            "intranet.corp", new String[]{"10.1.2.3"},
            "mixed.example.com", new String[]{"93.184.216.34", "192.168.1.10"},
            "public.example.com", new String[]{"93.184.216.34"});

    private static InetAddress[] resolve(String host) throws UnknownHostException {
        String[] ips = DNS.get(host);
        if (ips == null) {
            if (!host.matches("[0-9a-fA-F:.]+")) {
                throw new UnknownHostException(host);
            }
            ips = new String[]{host};
        }
        InetAddress[] out = new InetAddress[ips.length];
        for (int i = 0; i < ips.length; i++) {
            out[i] = InetAddress.getByName(ips[i]); // literal: no lookup
        }
        return out;
    }

    private final BackendUrlPolicy permissive = new BackendUrlPolicy(true, BackendUrlPolicyTest::resolve);
    private final BackendUrlPolicy strict = new BackendUrlPolicy(false, BackendUrlPolicyTest::resolve);

    @ParameterizedTest
    @ValueSource(strings = {
            "http://169.254.169.254",
            "http://169.254.169.254/latest/meta-data",
            "http://169.254.0.1:8080",
            "http://169.254.255.255",
            "http://[fd00:ec2::254]",
            "http://[::ffff:169.254.169.254]",
            "http://metadata.google.internal"})
    void cloudMetadataAddressesAreAlwaysBlocked(String url) {
        assertThat(permissive.violation(url)).hasValueSatisfying(r -> assertThat(r).contains("metadata"));
        assertThat(strict.violation(url)).hasValueSatisfying(r -> assertThat(r).contains("metadata"));
        assertThatThrownBy(() -> permissive.validate(url, "baseUrl"))
                .isInstanceOf(BadRequestException.class)
                .satisfies(e -> assertThat(((BadRequestException) e).getStatus().value()).isEqualTo(400));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://127.0.0.1:9001",
            "http://127.255.0.9",
            "http://localhost:9002",
            "http://[::1]:9003",
            "http://0.0.0.0:8080",
            "http://10.0.0.66",
            "http://172.16.0.1",
            "http://172.31.255.254",
            "http://192.168.1.20:8080",
            "http://[fe80::1]",
            "http://[fd12:3456::1]",
            "http://[::ffff:10.0.0.1]",
            "http://intranet.corp",
            "http://mixed.example.com"})
    void privateLoopbackAndLinkLocalAreBlockedWhenNotAllowed(String url) {
        assertThat(strict.violation(url)).hasValueSatisfying(r -> assertThat(r).contains("private network"));
        assertThatThrownBy(() -> strict.validate(url, "baseUrl")).isInstanceOf(BadRequestException.class);
        assertThat(permissive.violation(url)).isEmpty();
    }

    @Test
    void localDemoBackendsAreAllowedWhenPrivateBackendsAreAllowed() {
        for (int port = 9001; port <= 9003; port++) {
            String url = "http://127.0.0.1:" + port;
            assertThatCode(() -> permissive.validate(url, "baseUrl")).doesNotThrowAnyException();
        }
        assertThat(permissive.allowsPrivateBackends()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://public.example.com",
            "http://93.184.216.34:8080",
            "http://172.32.0.1",          // just outside 172.16.0.0/12
            "http://172.15.255.255",
            "http://[2606:4700::1111]",
            "http://not-yet-in-dns.example"}) // unresolvable: accepted, re-checked before every call
    void publicAddressesAreAllowedInStrictMode(String url) {
        assertThat(strict.violation(url)).isEmpty();
    }

    @Test
    void defaultConstructorReadsTheProperty() {
        assertThat(new BackendUrlPolicy(new BackendSecurityProperties(false)).allowsPrivateBackends()).isFalse();
        assertThat(new BackendUrlPolicy(new BackendSecurityProperties(false)).violation("http://127.0.0.1:9001"))
                .isPresent();
    }
}
