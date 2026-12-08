package com.smartlb.gateway.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Time-series sample of a backend's {@code /metrics} payload (see CONTRACTS.md §1).
 * {@code activeConnections} maps to the contract field {@code active_requests}.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "server_metric_logs",
        indexes = @Index(name = "idx_metric_logs_server_recorded", columnList = "backend_server_id, recorded_at"))
public class ServerMetricLog extends AuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @NotNull
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "backend_server_id", nullable = false,
            foreignKey = @ForeignKey(name = "fk_metric_logs_backend_server"))
    private BackendServer backendServer;

    /** Percent, 0-100. */
    @DecimalMin("0.0") @DecimalMax("100.0")
    @Column(name = "cpu_usage")
    private Double cpuUsage;

    /** Percent, 0-100. */
    @DecimalMin("0.0") @DecimalMax("100.0")
    @Column(name = "memory_usage")
    private Double memoryUsage;

    /** Milliseconds, >= 0. */
    @DecimalMin("0.0")
    @Column(name = "response_time_ms")
    private Double responseTimeMs;

    /** In-flight requests on the server, >= 0. */
    @Min(0)
    @Column(name = "active_connections")
    private Integer activeConnections;

    /** Fraction 0.0-1.0. */
    @DecimalMin("0.0") @DecimalMax("1.0")
    @Column(name = "error_rate")
    private Double errorRate;

    /**
     * {@code BackendServer.aiScore} (0-100) assigned in the poll cycle that stored this sample; null for rows
     * written before scoring finished (or before this column existed).
     */
    @DecimalMin("0.0") @DecimalMax("100.0")
    @Column(name = "ai_score")
    private Double aiScore;

    @NotNull
    @Column(name = "recorded_at", nullable = false)
    private Instant recordedAt = Instant.now();
}
