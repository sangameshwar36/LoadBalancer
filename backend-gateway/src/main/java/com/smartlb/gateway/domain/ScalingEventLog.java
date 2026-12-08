package com.smartlb.gateway.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * One applied scaling action on one server (autoscaler or manual pause/wake), for the decisions timeline.
 * Website and server are plain ids (no foreign keys) so the log outlives a removed server; it is deleted with the
 * website and pruned after {@code smartlb.autoscaling.log-retention}.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "scaling_event_logs",
        indexes = @Index(name = "idx_scaling_logs_website_ts", columnList = "website_id, event_timestamp"))
public class ScalingEventLog {

    public enum Action { SCALE_UP, SCALE_DOWN }

    public enum Trigger { AUTOSCALER, MANUAL }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "website_id", nullable = false)
    private UUID websiteId;

    @Column(name = "event_timestamp", nullable = false)
    private Instant timestamp;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Action action;

    @Enumerated(EnumType.STRING)
    @Column(name = "triggered_by", nullable = false, length = 20)
    private Trigger trigger;

    @Column(name = "server_id")
    private UUID serverId;

    @Column(name = "server_name", length = 100)
    private String serverName;

    /** Status the server ended in (PAUSED, HEALTHY, or CIRCUIT_OPEN when a woken server failed its check). */
    @Enumerated(EnumType.STRING)
    @Column(name = "resulting_status", length = 20)
    private ServerStatus resultingStatus;

    @Column(name = "current_saturation")
    private Double currentSaturation;

    @Column(name = "predicted_saturation")
    private Double predictedSaturation;

    @Column(name = "predicted_rps")
    private Double predictedRps;

    private Double confidence;

    @Column(nullable = false, length = 60)
    private String reason;

    @Column(length = 1000)
    private String explanation;

    @Column(name = "model_version", length = 60)
    private String modelVersion;
}
