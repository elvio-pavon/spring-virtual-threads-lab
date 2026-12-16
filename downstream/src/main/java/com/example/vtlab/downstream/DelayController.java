package com.example.vtlab.downstream;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class DelayController {

    private final StubProperties properties;
    private final Environment environment;
    private final Semaphore permits;
    private final AtomicInteger inFlight = new AtomicInteger();

    public DelayController(StubProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
        this.permits = properties.maxConcurrent() > 0 ? new Semaphore(properties.maxConcurrent()) : null;
    }

    @GetMapping("/delay")
    DelayResponse delay(@RequestParam(name = "ms", required = false) Integer ms) throws InterruptedException {
        int delayMs = ms == null ? properties.latencyMs() : ms;
        if (delayMs < 0 || delayMs > properties.maxLatencyMs()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "ms must be between 0 and " + properties.maxLatencyMs());
        }
        if (permits != null && !tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "downstream concurrency limit reached");
        }
        inFlight.incrementAndGet();
        try {
            if (delayMs > 0) {
                Thread.sleep(delayMs);
            }
            return new DelayResponse(delayMs, ThreadInfo.current());
        } finally {
            inFlight.decrementAndGet();
            if (permits != null) {
                permits.release();
            }
        }
    }

    @GetMapping("/status")
    StubStatus status() {
        boolean virtual = environment.getProperty("spring.threads.virtual.enabled", Boolean.class, false);
        return new StubStatus(inFlight.get(), properties.maxConcurrent(), virtual, ThreadInfo.current());
    }

    private boolean tryAcquire() throws InterruptedException {
        if (properties.acquireTimeout().isZero() || properties.acquireTimeout().isNegative()) {
            return permits.tryAcquire();
        }
        return permits.tryAcquire(properties.acquireTimeout().toNanos(), TimeUnit.NANOSECONDS);
    }

    public record DelayResponse(int sleptMs, ThreadInfo thread) {
    }
}
