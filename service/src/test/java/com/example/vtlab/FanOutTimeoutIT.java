package com.example.vtlab;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.vtlab.support.LabTestSupport;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * A timed-out executor fan-out returns 504 and returns the platform worker
 * to the pool. The second call would sit behind the abandoned HTTP read
 * if cancel did not interrupt it.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.threads.virtual.enabled=false",
            "lab.fanout.platform-pool-size=1",
            "lab.fanout.timeout=400ms",
            "lab.downstream.read-timeout=15s"
        })
class FanOutTimeoutIT extends LabTestSupport {

    @Autowired
    private TestRestTemplate rest;

    @Test
    void timeoutReturns504AndReleasesThePlatformPool() {
        try {
            wireMock().stubFor(get(urlPathEqualTo("/delay"))
                    .willReturn(aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"ok\":true}")
                            .withFixedDelay(20_000)));

            long started = System.nanoTime();
            ResponseEntity<String> timedOut =
                    rest.getForEntity("/lab/fanout?n=2&delayMs=0&strategy=executor", String.class);
            Duration firstCall = Duration.ofNanos(System.nanoTime() - started);
            assertThat(timedOut.getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
            assertThat(firstCall).isLessThan(Duration.ofSeconds(5));

            wireMock().stubFor(get(urlPathEqualTo("/delay"))
                    .willReturn(aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"ok\":true}")));

            long secondStarted = System.nanoTime();
            ResponseEntity<String> followed =
                    rest.getForEntity("/lab/fanout?n=1&delayMs=0&strategy=executor", String.class);
            Duration secondCall = Duration.ofNanos(System.nanoTime() - secondStarted);
            assertThat(followed.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(secondCall).isLessThan(Duration.ofSeconds(5));
        } finally {
            wireMock().resetAll();
            wireMock().stubFor(get(urlPathEqualTo("/delay"))
                    .willReturn(aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"ok\":true}")));
        }
    }
}
