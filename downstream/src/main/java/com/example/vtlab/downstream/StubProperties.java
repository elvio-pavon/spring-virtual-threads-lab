package com.example.vtlab.downstream;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "stub")
public record StubProperties(
        @DefaultValue("200") int latencyMs,
        @DefaultValue("60000") int maxLatencyMs,
        @DefaultValue("0") int maxConcurrent,
        @DefaultValue("0ms") Duration acquireTimeout
) {
}
