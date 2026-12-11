package com.smartlb.gateway.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import org.hibernate.annotations.DynamicUpdate;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * One upstream server in a website's pool. Status/score fields are maintained by the metric poller and ml-engine.
 * <p>
 * Metric logs are deliberately not mapped as a collection here (unbounded time series); they are removed in bulk by
 * {@code ServerMetricLogRepository} before a server or website is deleted.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@DynamicUpdate // poller and API write different columns; never overwrite the other's changes
@Table(name = "backend_servers",
        uniqueConstraints = @UniqueConstraint(name = "uk_backend_servers_website_base_url",
                columnNames = {"website_id", "base_url"}),
        indexes = @Index(name = "idx_backend_servers_website_id", columnList = "website_id"))
public class BackendServer extends AuditableEntity {

    public static final double MIN_AI_SCORE = 0.0;
    public static final double MAX_AI_SCORE = 100.0;
    public static final double DEFAULT_AI_SCORE = 50.0;

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @NotNull
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "website_id", nullable = false, foreignKey = @ForeignKey(name = "fk_backend_servers_website"))
    private Website website;

    @NotBlank
    @Size(max = 100)
    @Column(name = "server_name", nullable = false, length = 100)
    private String serverName;

    /** Scheme + host + optional port, no trailing slash, e.g. {@code http://127.0.0.1:9001}. */
    @NotBlank
    @Size(max = 2048)
    @Pattern(regexp = "^https?://[^\\s/]+(:\\d{1,5})?(/[^\\s]*)?$", message = "must be an http(s) URL")
    @Column(name = "base_url", nullable = false, length = 2048)
    private String baseUrl;

    @NotBlank
    @Pattern(regexp = "^/.*", message = "must start with '/'")
    @Column(name = "health_endpoint", nullable = false, length = 255)
    private String healthEndpoint = "/health";

    @NotBlank
    @Pattern(regexp = "^/.*", message = "must start with '/'")
    @Column(name = "metrics_endpoint", nullable = false, length = 255)
    private String metricsEndpoint = "/metrics";

    /**
     * Optional Docker container that runs this backend. When set, the autoscaler stops / starts the container on
     * scale-down / scale-up; when null, it uses the backend's HTTP {@code /lifecycle/pause|resume} hooks instead
     * (e.g. hosted backends such as Render URLs).
     */
    @Size(max = 128)
    @Column(name = "container_name", length = 128)
    private String containerName;

    /** Whether scale-down/up should stop/start a Docker container rather than call the HTTP lifecycle hooks. */
    public boolean hasContainer() {
        return containerName != null && !containerName.isBlank();
    }

    @NotNull
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private ServerStatus status = ServerStatus.HEALTHY;

    @NotNull
    @DecimalMin("0.0")
    @DecimalMax("100.0")
    @Column(name = "ai_score", nullable = false)
    private Double aiScore = DEFAULT_AI_SCORE;

    @NotNull
    @Min(0)
    @Column(name = "consecutive_failures", nullable = false)
    private Integer consecutiveFailures = 0;

    @Column(name = "last_checked_at")
    private Instant lastCheckedAt;

    public BackendServer(String serverName, String baseUrl) {
        this.serverName = serverName;
        this.baseUrl = baseUrl;
    }

    /** Puts the server back to its initial state, e.g. after its base URL was changed. */
    public void resetRuntimeState() {
        this.status = ServerStatus.HEALTHY;
        this.aiScore = DEFAULT_AI_SCORE;
        this.consecutiveFailures = 0;
        this.lastCheckedAt = null;
    }

    /** Sets the score, clamped into [0, 100]. */
    public void setAiScore(Double aiScore) {
        if (aiScore == null || aiScore.isNaN()) {
            this.aiScore = DEFAULT_AI_SCORE;
            return;
        }
        this.aiScore = Math.max(MIN_AI_SCORE, Math.min(MAX_AI_SCORE, aiScore));
    }
}
