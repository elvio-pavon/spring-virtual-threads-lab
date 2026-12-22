package com.example.vtlab.downstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

@AutoConfigureTestRestTemplate
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "stub.max-concurrent=1",
            "stub.acquire-timeout=0ms",
            "stub.latency-ms=0"
        })
class DelayControllerTest {

    @Autowired
    private TestRestTemplate rest;

    @Test
    void zeroDelayReturnsImmediatelyOnAPlatformThread() {
        ResponseEntity<DelayController.DelayResponse> response =
                rest.getForEntity("/delay?ms=0", DelayController.DelayResponse.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().sleptMs()).isZero();
        assertThat(response.getBody().thread().virtual()).isFalse();
    }

    @Test
    void overlapBeyondThePermitIsRejected() throws Exception {
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ResponseEntity<String>> first =
                    callers.submit(() -> rest.getForEntity("/delay?ms=2000", String.class));
            await().atMost(Duration.ofSeconds(10)).until(this::inFlight, count -> count == 1);

            ResponseEntity<String> second = rest.getForEntity("/delay?ms=50", String.class);
            assertThat(second.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

            ResponseEntity<String> completed = first.get();
            assertThat(completed.getStatusCode()).isEqualTo(HttpStatus.OK);
        }
    }

    private int inFlight() {
        ResponseEntity<StubStatus> status = rest.getForEntity("/status", StubStatus.class);
        assertThat(status.getBody()).isNotNull();
        return status.getBody().inFlight();
    }

    @Test
    void negativeDelayIsRejected() {
        ResponseEntity<String> response = rest.getForEntity("/delay?ms=-1", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
