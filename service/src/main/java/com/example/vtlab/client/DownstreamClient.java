package com.example.vtlab.client;

import com.example.vtlab.config.LabProperties;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;

/**
 * Blocking HTTP call on the caller thread.
 *
 * <p>{@link HttpClient#send} blocks the caller, same as a socket read, and throws
 * {@link InterruptedException} when the thread is interrupted. Fan-out timeout
 * cancels the worker with interrupt, so the platform-pool thread is released
 * instead of sitting until the read timeout. {@code HttpURLConnection} does not
 * do that.
 */
@Component
public class DownstreamClient {

    private final HttpClient httpClient;
    private final String baseUrl;
    private final Duration readTimeout;

    public DownstreamClient(LabProperties properties) {
        LabProperties.Downstream downstream = properties.downstream();
        String url = downstream.baseUrl().toString();
        this.baseUrl = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        this.readTimeout = downstream.readTimeout();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(downstream.connectTimeout())
                .build();
    }

    /**
     * Blocks until the stub responds, the read timeout fires, or this thread is interrupted.
     * 4xx and 5xx are returned, not thrown, so a downstream limit shows up as a status code.
     */
    public DownstreamReply get(int delayMs) {
        URI uri = URI.create(baseUrl + "/delay?ms=" + delayMs);
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(readTimeout).GET().build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String body = response.body() == null ? "" : response.body();
            return new DownstreamReply(response.statusCode(), body);
        } catch (InterruptedException ex) {
            // Do not restore the interrupt flag. This thread is often a pool worker;
            // leaving it interrupted would cancel the next task the pool runs.
            throw new IllegalStateException("downstream call interrupted", ex);
        } catch (IOException ex) {
            throw new ResourceAccessException("Downstream call failed: " + ex.getMessage(), ex);
        }
    }
}
