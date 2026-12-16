package com.example.vtlab.config;

import com.example.vtlab.pinning.PinningMode;
import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "lab")
public record LabProperties(
        Db db,
        Downstream downstream,
        Fanout fanout,
        Pinning pinning,
        Gate gate
) {
    public LabProperties {
        if (db == null) {
            db = new Db(200, 60_000);
        }
        if (downstream == null) {
            downstream = new Downstream(URI.create("http://localhost:8081"), Duration.ofSeconds(2), Duration.ofSeconds(10));
        }
        if (fanout == null) {
            fanout = new Fanout(20, 64, Duration.ofSeconds(30));
        }
        if (pinning == null) {
            pinning = new Pinning(PinningMode.NONE);
        }
        if (gate == null) {
            gate = new Gate(false);
        }
    }

    public record Db(
            @DefaultValue("200") int defaultDelayMs,
            @DefaultValue("60000") int maxDelayMs
    ) {
    }

    public record Downstream(
            @DefaultValue("http://localhost:8081") URI baseUrl,
            @DefaultValue("2s") Duration connectTimeout,
            @DefaultValue("10s") Duration readTimeout
    ) {
    }

    public record Fanout(
            @DefaultValue("20") int platformPoolSize,
            @DefaultValue("64") int maxCalls,
            @DefaultValue("30s") Duration timeout
    ) {
    }

    public record Pinning(
            @DefaultValue("none") PinningMode mode
    ) {
    }

    public record Gate(
            @DefaultValue("false") boolean enabled
    ) {
    }
}
