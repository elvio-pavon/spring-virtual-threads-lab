package com.example.vtlab.web;

import com.example.vtlab.config.LabProperties;
import com.example.vtlab.pinning.BlockingPin;
import com.example.vtlab.pinning.PinningMode;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class PinningController {

    private final BlockingPin pinning;
    private final LabProperties properties;

    public PinningController(BlockingPin pinning, LabProperties properties) {
        this.pinning = pinning;
        this.properties = properties;
    }

    /**
     * Blocks for {@code delayMs} under the selected pinning mode.
     * The wait is {@link Thread#sleep}, not a database or HTTP call, so a JFR
     * recording of this endpoint is about the lock or the native frame only.
     * Pass {@code pinning} on {@code /lab/db} or {@code /lab/http} to wrap real I/O instead.
     */
    @GetMapping("/lab/pinning")
    PinningResponse pinning(
            @RequestParam(name = "delayMs", required = false) Integer delayMs,
            @RequestParam(name = "mode", required = false) String mode) {
        int delay = RequestChecks.delayMs(delayMs, properties.db());
        PinningMode selected = RequestChecks.pinningMode(mode, properties.pinning().mode());
        pinning.around(selected, () -> sleep(delay));
        return new PinningResponse(selected.wireName(), delay, ThreadInfo.current());
    }

    private static void sleep(int delayMs) {
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "interrupted", ex);
        }
    }
}
