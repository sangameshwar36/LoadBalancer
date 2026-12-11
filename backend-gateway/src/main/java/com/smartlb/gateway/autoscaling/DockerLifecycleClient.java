package com.smartlb.gateway.autoscaling;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.transport.DockerHttpClient;
import com.github.dockerjava.zerodep.ZerodepDockerHttpClient;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Starts and stops backend containers through the Docker Engine API ({@code smartlb.docker.host}, by default
 * {@code unix:///var/run/docker.sock}). Used by {@link ServerLifecycleService} for servers registered with a
 * {@code containerName}; servers without one keep the HTTP {@code /lifecycle/*} hooks of {@link LifecycleClient}.
 * <p>
 * The Docker client is created on first use, so the gateway starts (and every non-container backend works) on hosts
 * without Docker. Never throws: failures are logged and reported as {@code false}.
 */
@Slf4j
@Component
public class DockerLifecycleClient {

    /** Docker's own container-name rule, capped at a length that fits the column. */
    private static final Pattern VALID_NAME = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}$");

    private final DockerProperties props;
    private volatile DockerClient client;

    public DockerLifecycleClient(DockerProperties props) {
        this.props = props;
    }

    public boolean enabled() {
        return props.enabled();
    }

    /**
     * Checks a tenant-supplied container name.
     *
     * @return why the name is refused, or empty if it may be used
     */
    public Optional<String> nameViolation(String containerName) {
        if (!props.enabled()) {
            return Optional.of("Docker container control is disabled on this gateway (smartlb.docker.enabled=false)");
        }
        if (containerName == null || !VALID_NAME.matcher(containerName).matches()) {
            return Optional.of("must be a valid Docker container name ([a-zA-Z0-9][a-zA-Z0-9_.-]*, at most 128 chars)");
        }
        String prefix = props.containerNamePrefix();
        if (!prefix.isEmpty() && !containerName.startsWith(prefix)) {
            return Optional.of("must start with '" + prefix + "'");
        }
        return Optional.empty();
    }

    /**
     * {@code docker stop}: SIGTERM, then SIGKILL after {@code stopTimeout}. An already stopped container counts as
     * success.
     *
     * @return true if the container is stopped
     */
    public boolean stopContainer(String containerName) {
        if (nameViolation(containerName).isPresent()) {
            log.warn("Refusing to stop container '{}': {}", containerName, nameViolation(containerName).get());
            return false;
        }
        try {
            client().stopContainerCmd(containerName)
                    .withTimeout((int) Math.max(0, props.stopTimeout().toSeconds()))
                    .exec();
            log.info("Docker container {} stopped", containerName);
            return true;
        } catch (NotModifiedException e) {
            log.info("Docker container {} was already stopped", containerName);
            return true;
        } catch (Exception e) {
            log.warn("docker stop {} failed: {}", containerName, e.toString());
            return false;
        }
    }

    /**
     * {@code docker start}. An already running container counts as success. Readiness is not checked here: callers
     * wait for the backend's health endpoint.
     *
     * @return true if the container is running
     */
    public boolean startContainer(String containerName) {
        if (nameViolation(containerName).isPresent()) {
            log.warn("Refusing to start container '{}': {}", containerName, nameViolation(containerName).get());
            return false;
        }
        try {
            client().startContainerCmd(containerName).exec();
            log.info("Docker container {} started", containerName);
            return true;
        } catch (NotModifiedException e) {
            log.info("Docker container {} was already running", containerName);
            return true;
        } catch (Exception e) {
            log.warn("docker start {} failed: {}", containerName, e.toString());
            return false;
        }
    }

    private DockerClient client() {
        DockerClient c = client;
        if (c == null) {
            synchronized (this) {
                c = client;
                if (c == null) {
                    c = client = create();
                }
            }
        }
        return c;
    }

    private DockerClient create() {
        DockerClientConfig config = config();
        DockerClient c = DockerClientImpl.getInstance(config, httpClient(config));
        log.info("Docker lifecycle client created for {}", props.host());
        return c;
    }

    DockerClientConfig config() {
        return DefaultDockerClientConfig.createDefaultConfigBuilder()
                .withDockerHost(props.host())
                .build();
    }

    /**
     * Builds the transport. Package-private so a unit test can build it without a Docker daemon: building opens no
     * connection, but it does load the transport's classes, so a dependency clash fails the build, not production.
     */
    DockerHttpClient httpClient(DockerClientConfig config) {
        // docker stop blocks for up to stopTimeout, so the response timeout must outlast it
        Duration response = props.apiTimeout().compareTo(props.stopTimeout().plusSeconds(10)) > 0
                ? props.apiTimeout() : props.stopTimeout().plusSeconds(10);
        return new ZerodepDockerHttpClient.Builder()
                .dockerHost(config.getDockerHost())
                .sslConfig(config.getSSLConfig())
                .maxConnections(16)
                .connectionTimeout(Duration.ofSeconds(5))
                .responseTimeout(response)
                .build();
    }

    @PreDestroy
    void close() {
        DockerClient c = client;
        if (c != null) {
            try {
                c.close();
            } catch (Exception e) {
                log.debug("Closing the Docker client failed: {}", e.toString());
            }
        }
    }
}
