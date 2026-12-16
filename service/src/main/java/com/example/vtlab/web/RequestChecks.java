package com.example.vtlab.web;

import com.example.vtlab.config.LabProperties;
import com.example.vtlab.pinning.PinningMode;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public final class RequestChecks {

    private RequestChecks() {
    }

    public static int delayMs(Integer requested, LabProperties.Db db) {
        int delay = requested == null ? db.defaultDelayMs() : requested;
        if (delay < 0 || delay > db.maxDelayMs()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "delayMs must be between 0 and " + db.maxDelayMs());
        }
        return delay;
    }

    public static int fanOutCount(int requested, int maxCalls) {
        if (requested < 1 || requested > maxCalls) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "n must be between 1 and " + maxCalls);
        }
        return requested;
    }

    public static PinningMode pinningMode(String requested, PinningMode configured) {
        if (requested == null || requested.isBlank()) {
            return configured;
        }
        try {
            return PinningMode.parse(requested);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    public static String fanOutStrategy(String requested) {
        if (requested == null || requested.isBlank()) {
            return "executor";
        }
        String normalized = requested.trim().toLowerCase();
        if (!normalized.equals("executor") && !normalized.equals("structured")) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "strategy must be executor or structured");
        }
        return normalized;
    }
}
