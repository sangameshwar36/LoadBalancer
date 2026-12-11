package com.smartlb.gateway.domain;

import jakarta.persistence.CascadeType;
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
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import org.hibernate.annotations.ColumnDefault;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * A customer's site, matched by the reverse proxy on the incoming {@code Host} header ({@link #domainHost}).
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "websites",
        uniqueConstraints = @UniqueConstraint(name = "uk_websites_domain_host", columnNames = "domain_host"),
        indexes = {
                @Index(name = "idx_websites_domain_host", columnList = "domain_host"),
                @Index(name = "idx_websites_customer_id", columnList = "customer_id")
        })
public class Website extends AuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @NotNull
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "customer_id", nullable = false, foreignKey = @ForeignKey(name = "fk_websites_customer"))
    private Customer customer;

    @NotBlank
    @Size(max = 100)
    @Column(nullable = false, length = 100)
    private String name;

    /** Lower-case host name without port, e.g. {@code sample-clg.local}. */
    @NotBlank
    @Size(max = 253)
    @Pattern(regexp = "^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$",
            message = "must be a valid lower-case host name without scheme or port")
    @Column(name = "domain_host", nullable = false, length = 253)
    private String domainHost;

    @NotNull
    @Enumerated(EnumType.STRING)
    @Column(name = "routing_strategy", nullable = false, length = 20)
    private RoutingStrategy routingStrategy = RoutingStrategy.AI_WEIGHTED;

    @NotNull
    @Column(name = "is_active", nullable = false)
    private Boolean isActive = Boolean.TRUE;

    // ---- AI autoscaling (CONTRACTS.md §8). Column defaults let ddl-auto=update add them to existing tables.

    /** Off by default: a pool stays static until its owner opts in. */
    @NotNull
    @ColumnDefault("false")
    @Column(name = "autoscaling_enabled", nullable = false)
    private Boolean autoscalingEnabled = Boolean.FALSE;

    @NotNull
    @Min(1)
    @Max(256)
    @ColumnDefault("2")
    @Column(name = "min_active_servers", nullable = false)
    private Integer minActiveServers = 2;

    @NotNull
    @Min(1)
    @Max(256)
    @ColumnDefault("5")
    @Column(name = "max_active_servers", nullable = false)
    private Integer maxActiveServers = 5;

    /** Minimum seconds after any scaling action before the next scale-down (scale-ups are not delayed). */
    @NotNull
    @Min(0)
    @Max(3600)
    @ColumnDefault("25")
    @Column(name = "cooldown_seconds", nullable = false)
    private Integer cooldownSeconds = 25;

    // ---- Proxy rate limiting (token buckets). null = no limit. Nullable, so ddl-auto=update adds them as-is.

    /** All of this website's traffic together: sustained requests per second. */
    @Min(1)
    @Max(1_000_000)
    @Column(name = "requests_per_second")
    private Integer requestsPerSecond;

    /** Short bursts above {@link #requestsPerSecond} the website accepts (bucket size); null = same as the rate. */
    @Min(1)
    @Max(10_000_000)
    @Column(name = "burst_capacity")
    private Integer burstCapacity;

    /** Each client IP (IPv6: each /64) separately: sustained requests per second. */
    @Min(1)
    @Max(1_000_000)
    @Column(name = "per_client_requests_per_second")
    private Integer perClientRequestsPerSecond;

    /** Per-client bucket size; null = same as {@link #perClientRequestsPerSecond}. */
    @Min(1)
    @Max(10_000_000)
    @Column(name = "per_client_burst_capacity")
    private Integer perClientBurstCapacity;

    @OneToMany(mappedBy = "website", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<BackendServer> backendServers = new ArrayList<>();

    public Website(String name, String domainHost) {
        this.name = name;
        this.domainHost = domainHost;
    }

    public boolean isAutoscalingEnabled() {
        return Boolean.TRUE.equals(autoscalingEnabled);
    }

    public void addBackendServer(BackendServer server) {
        backendServers.add(server);
        server.setWebsite(this);
    }

    public void removeBackendServer(BackendServer server) {
        backendServers.remove(server);
        server.setWebsite(null);
    }
}
