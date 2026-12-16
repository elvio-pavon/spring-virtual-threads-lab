package com.example.vtlab.client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class DownstreamClient {

    private final RestClient restClient;

    public DownstreamClient(RestClient restClient) {
        this.restClient = restClient;
    }

    /**
     * Blocks the caller until the stub responds or the read timeout fires.
     * 4xx and 5xx are returned, not thrown, so a downstream limit shows up as a status code.
     */
    public DownstreamReply get(int delayMs) {
        return restClient.get()
                .uri(builder -> builder.path("/delay").queryParam("ms", delayMs).build())
                .exchange((request, response) -> {
                    try {
                        byte[] bytes = response.getBody().readAllBytes();
                        return new DownstreamReply(
                                response.getStatusCode().value(),
                                new String(bytes, StandardCharsets.UTF_8));
                    } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                    }
                });
    }
}
