package com.example.vtlab.fanout;

import com.example.vtlab.client.DownstreamClient;
import com.example.vtlab.client.DownstreamReply;
import com.example.vtlab.config.LabProperties;
import com.example.vtlab.web.ThreadInfo;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@Component
public class ExecutorFanOut {

    public static final String NAME = "executor";

    private final ExecutorService executor;
    private final DownstreamClient client;
    private final LabProperties properties;

    public ExecutorFanOut(ExecutorService executor, DownstreamClient client, LabProperties properties) {
        this.executor = executor;
        this.client = client;
        this.properties = properties;
    }

    public List<CallResult> callAll(int count, int delayMs) {
        List<Future<CallResult>> futures = new ArrayList<>(count);
        try {
            for (int index = 0; index < count; index++) {
                int callIndex = index;
                futures.add(executor.submit(() -> callOne(callIndex, delayMs)));
            }
            long deadline = System.nanoTime() + properties.fanout().timeout().toNanos();
            List<CallResult> results = new ArrayList<>(count);
            for (Future<CallResult> future : futures) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Fan-out timed out waiting for a call");
                }
                try {
                    results.add(future.get(remaining, TimeUnit.NANOSECONDS));
                } catch (TimeoutException ex) {
                    throw new ResponseStatusException(
                            HttpStatus.GATEWAY_TIMEOUT, "Fan-out timed out waiting for a call", ex);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Fan-out was interrupted", ex);
                } catch (ExecutionException ex) {
                    throw new ResponseStatusException(
                            HttpStatus.BAD_GATEWAY, "Fan-out call failed", ex.getCause() == null ? ex : ex.getCause());
                }
            }
            results.sort(Comparator.comparingInt(CallResult::index));
            return results;
        } finally {
            for (Future<CallResult> future : futures) {
                future.cancel(true);
            }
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
