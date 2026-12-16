package com.example.vtlab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.vtlab.support.LabTestSupport;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * Pool size 2 (Flyway needs a second connection while it migrates), both slots
 * held, one more waiter blocked in acquire. The assertion is the Hikari gauges
 * (active stays at the limit, pending is non-zero), then every waiter completes
 * after release. No latency bound.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.threads.virtual.enabled=true",
            "spring.datasource.hikari.maximum-pool-size=2",
            "spring.datasource.hikari.minimum-idle=0",
            "spring.datasource.hikari.connection-timeout=15000",
            "lab.gate.enabled=true"
        })
class HikariPoolLimitIT extends LabTestSupport {

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate rest;

    @Test
    void poolLimitLeavesWaitersPendingUntilTheConnectionIsReleased() throws Exception {
        rest.postForEntity("/lab/internal/arm", null, Void.class);
        RestClient blocking = blockingClient();
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> holders = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                holders.add(callers.submit(() -> postHold(blocking)));
            }
            await().atMost(Duration.ofSeconds(15)).until(this::holding, count -> count == 2);

            List<Future<Integer>> waiters = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                waiters.add(callers.submit(() -> postHold(blocking)));
            }
            await().atMost(Duration.ofSeconds(15))
                    .until(() -> gauge("hikaricp.connections.pending"), pending -> pending >= 1.0);
            assertThat(gauge("hikaricp.connections.active")).isEqualTo(2.0);
            assertThat(holding()).isEqualTo(2);

            assertThat(rest.postForEntity("/lab/internal/release-connections", null, Void.class).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
            for (Future<Integer> holder : holders) {
                assertThat(holder.get()).isEqualTo(200);
            }
            for (Future<Integer> waiter : waiters) {
                assertThat(waiter.get()).isEqualTo(200);
            }
        }
    }

    private RestClient blockingClient() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(20));
        return RestClient.builder().baseUrl("http://127.0.0.1:" + port).requestFactory(factory).build();
    }

    private static int postHold(RestClient client) {
        return client.post().uri("/lab/internal/hold-connection").retrieve().toBodilessEntity().getStatusCode().value();
    }

    private int holding() {
        Integer count = rest.getForObject("/lab/internal/holding", Integer.class);
        assertThat(count).isNotNull();
        return count;
    }

    private double gauge(String name) {
        MetricPayload payload = rest.getForObject("/actuator/metrics/" + name, MetricPayload.class);
        assertThat(payload).isNotNull();
        return payload.value();
    }

    record MetricPayload(List<Measurement> measurements) {
        double value() {
            return measurements.stream()
                    .filter(measurement -> "VALUE".equals(measurement.statistic()))
                    .mapToDouble(Measurement::value)
                    .findFirst()
                    .orElseThrow();
        }
    }

    record Measurement(String statistic, double value) {
    }
}
