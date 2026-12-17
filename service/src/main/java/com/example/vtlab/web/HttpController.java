package com.example.vtlab.web;

import com.example.vtlab.client.DownstreamClient;
import com.example.vtlab.client.DownstreamReply;
import com.example.vtlab.config.LabProperties;
import com.example.vtlab.pinning.BlockingPin;
import com.example.vtlab.pinning.PinningMode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HttpController {

    private final DownstreamClient client;
    private final BlockingPin pinning;
    private final LabProperties properties;

    public HttpController(DownstreamClient client, BlockingPin pinning, LabProperties properties) {
        this.client = client;
        this.pinning = pinning;
        this.properties = properties;
    }

    @GetMapping("/lab/http")
    ResponseEntity<HttpResponse> http(
            @RequestParam(name = "delayMs", required = false) Integer delayMs,
            @RequestParam(name = "pinning", required = false) String pinningMode) {
        int delay = RequestChecks.httpDelayMs(delayMs, properties.db(), properties.downstream().readTimeout());
        PinningMode mode = RequestChecks.pinningMode(pinningMode, properties.pinning().mode());
        DownstreamReply reply = pinning.call(mode, () -> client.get(delay));
        HttpResponse body = new HttpResponse(delay, mode.wireName(), reply.status(), reply.body(), ThreadInfo.current());
        return ResponseEntity.status(reply.status()).body(body);
    }
}
