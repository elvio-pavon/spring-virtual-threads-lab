package com.example.vtlab;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.threads.virtual.enabled=true")
class VirtualModeIT extends ThreadModeTestBase {

    @Autowired
    private TestRestTemplate metrics;

    @Override
    boolean virtualRequests() {
        return true;
    }

    @Test
    void prometheusExportsHikariAndJvmThreadMetrics() {
        String prometheus = metrics.getForObject("/actuator/prometheus", String.class);
        assertThat(prometheus).contains("hikaricp_connections_active");
        assertThat(prometheus).contains("hikaricp_connections_idle");
        assertThat(prometheus).contains("hikaricp_connections_pending");
        assertThat(prometheus).contains("hikaricp_connections_acquire");
        assertThat(prometheus).contains("jvm_threads_live");
    }

    @Test
    void connectionGateStaysOff() {
        assertThat(metrics.postForEntity("/lab/internal/hold-connection", null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }
}
