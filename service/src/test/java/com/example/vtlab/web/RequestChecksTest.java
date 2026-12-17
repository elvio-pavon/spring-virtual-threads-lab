package com.example.vtlab.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.vtlab.config.LabProperties;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class RequestChecksTest {

    private final LabProperties.Db db = new LabProperties.Db(200, 60_000);

    @Test
    void httpDelayAboveTheReadTimeoutIsRejected() {
        assertThatThrownBy(() -> RequestChecks.httpDelayMs(5_000, db, Duration.ofSeconds(2)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("read timeout");
    }

    @Test
    void httpDelayWithinTheReadTimeoutIsAccepted() {
        assertThat(RequestChecks.httpDelayMs(1_000, db, Duration.ofSeconds(65))).isEqualTo(1_000);
    }
}
