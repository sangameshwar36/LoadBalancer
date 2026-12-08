package com.smartlb.gateway.monitoring;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Scheduled poll ticks and pruning run only when {@code smartlb.poller.enabled=true} (off in tests). */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "smartlb.poller.enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {
}
