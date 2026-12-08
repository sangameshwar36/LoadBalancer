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
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * A scheduled high-traffic window of a website (seasonal sale, exam results, ...). While it is pre-warming or
 * running, the autoscaler keeps at least {@link #targetMinServers} active and sizes the pool for
 * {@link #expectedTrafficMultiplier} x the current traffic.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "traffic_events",
        indexes = @Index(name = "idx_traffic_events_website_start", columnList = "website_id, start_time"))
public class TrafficEvent extends AuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "website_id", nullable = false, foreignKey = @ForeignKey(name = "fk_traffic_events_website"))
    private Website website;

    @Column(name = "event_name", nullable = false, length = 200)
    private String eventName;

    @Column(name = "start_time", nullable = false)
    private Instant startTime;

    @Column(name = "end_time", nullable = false)
    private Instant endTime;

    @Column(name = "pre_warm_minutes", nullable = false)
    private Integer preWarmMinutes = 15;

    @Column(name = "target_min_servers", nullable = false)
    private Integer targetMinServers = 1;

    @Column(name = "expected_traffic_multiplier", nullable = false)
    private Double expectedTrafficMultiplier = 1.0;

    public enum Phase { SCHEDULED, PRE_WARMING, ACTIVE, ENDED }

    public Phase phaseAt(Instant now) {
        if (!now.isBefore(endTime)) {
            return Phase.ENDED;
        }
        if (!now.isBefore(startTime)) {
            return Phase.ACTIVE;
        }
        return now.isBefore(startTime.minusSeconds(60L * preWarmMinutes)) ? Phase.SCHEDULED : Phase.PRE_WARMING;
    }
}
