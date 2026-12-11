package com.smartlb.gateway.autoscaling;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.transport.DockerHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Builds the real Docker transport without a Docker daemon. Building loads the transport's classes, so a dependency
 * mismatch (e.g. {@code NoClassDefFoundError: org/apache/hc/client5/http/ssl/TlsSocketStrategy} when Spring Boot's
 * BOM downgrades httpclient5 under docker-java-transport-httpclient5) fails here instead of on the first scale-down.
 */
class DockerLifecycleClientTest {

    private static DockerLifecycleClient client(String host) {
        return new DockerLifecycleClient(new DockerProperties(true, host, "smartlb-server-", Duration.ofSeconds(10),
                Duration.ofSeconds(30), Duration.ofMillis(500), Duration.ofSeconds(5)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"unix:///var/run/docker.sock", "tcp://127.0.0.1:2375"})
    void buildsTransportAndDockerClient(String host) throws Exception {
        DockerLifecycleClient docker = client(host);
        DockerClientConfig config = docker.config();
        assertThat(config.getDockerHost().toString()).isEqualTo(host);

        try (DockerHttpClient http = docker.httpClient(config);
             DockerClient dockerClient = DockerClientImpl.getInstance(config, http)) {
            assertThat(http).isNotNull();
            assertThat(dockerClient).isNotNull();
        }
    }

    @Test
    void unreachableDaemonIsReportedAsFailureNotThrown() {
        // Goes through create() and a real request on the transport: every class on that path gets loaded.
        DockerLifecycleClient docker = client("unix:///tmp/smartlb-no-docker-" + UUID.randomUUID() + ".sock");
        assertThat(docker.stopContainer("smartlb-server-1")).isFalse();
        assertThat(docker.startContainer("smartlb-server-1")).isFalse();
        docker.close();
    }

    @Test
    void containerNamePolicy() {
        DockerLifecycleClient docker = client("unix:///var/run/docker.sock");
        assertThat(docker.nameViolation("smartlb-server-1")).isEmpty();
        assertThat(docker.nameViolation("smartlb-server-a.b_c")).isEmpty();
        assertThat(docker.nameViolation("postgres")).isPresent();
        assertThat(docker.nameViolation("smartlb-server-1;rm")).isPresent();
        assertThat(docker.nameViolation(null)).isPresent();
        // a refused name never reaches the daemon
        assertThat(docker.stopContainer("postgres")).isFalse();
    }
}
