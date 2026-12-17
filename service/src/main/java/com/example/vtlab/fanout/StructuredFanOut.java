package com.example.vtlab.fanout;

import com.example.vtlab.client.DownstreamClient;
import com.example.vtlab.client.DownstreamReply;
import com.example.vtlab.config.LabProperties;
import com.example.vtlab.web.ThreadInfo;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.StructuredTaskScope;
import java.util.concurrent.StructuredTaskScope.Joiner;
import java.util.concurrent.StructuredTaskScope.Subtask;
import java.util.concurrent.ThreadFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

/**
 * Fan-out with {@link StructuredTaskScope}, a preview API on JDK 25 (JEP 505).
 *
 * <p>Forks use the scope's thread factory. The default factory is virtual threads,
 * and this class keeps that. The forks stay on virtual threads when the request
 * itself is running on a Tomcat platform thread. That is a property of the API,
 * not of {@code spring.threads.virtual.enabled}.
 *
 * <p>{@link Joiner#allSuccessfulOrThrow()} cancels the other forks if one throws.
 * HTTP errors are returned as {@link CallResult}s, so the scope only fails on
 * an unexpected exception or on {@code withTimeout}.
 *
 * <p>On timeout the scope interrupts the forks and {@code close()} waits until
 * they finish. {@code DownstreamClient} uses blocking {@code HttpClient.send},
 * which throws {@code InterruptedException}, so that wait ends when the call
 * unblocks rather than when the read timeout expires.
 */
@Component
public class StructuredFanOut {

    public static final String NAME = "structured";

    private final DownstreamClient client;
    private final LabProperties properties;

    public StructuredFanOut(DownstreamClient client, LabProperties properties) {
        this.client = client;
        this.properties = properties;
    }

    public List<CallResult> callAll(int count, int delayMs) {
        ThreadFactory factory = Thread.ofVirtual().name("fanout-sc-", 0).factory();
        try (var scope = StructuredTaskScope.open(
                Joiner.<CallResult>allSuccessfulOrThrow(),
                config -> config.withName("fan-out")
                        .withTimeout(properties.fanout().timeout())
                        .withThreadFactory(factory))) {
            for (int index = 0; index < count; index++) {
                int callIndex = index;
                scope.fork(() -> callOne(callIndex, delayMs));
            }
            return scope.join().map(Subtask::get).sorted(Comparator.comparingInt(CallResult::index)).toList();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Fan-out was interrupted", ex);
        } catch (StructuredTaskScope.TimeoutException ex) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Fan-out timed out", ex);
        } catch (StructuredTaskScope.FailedException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Fan-out subtask failed", ex);
        }
    }

    private CallResult callOne(int index, int delayMs) {
        ThreadInfo worker = ThreadInfo.current();
        try {
            DownstreamReply reply = client.get(delayMs);
            return new CallResult(index, worker, reply.status(), reply.body());
        } catch (RestClientException ex) {
            return new CallResult(index, worker, 0, ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
    }
}
