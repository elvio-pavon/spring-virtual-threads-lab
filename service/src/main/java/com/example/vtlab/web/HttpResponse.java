package com.example.vtlab.web;

public record HttpResponse(
        int delayMs,
        String pinning,
        int downstreamStatus,
        String body,
        ThreadInfo thread
) {
}
