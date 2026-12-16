package com.example.vtlab.web;

public record ModeResponse(
        boolean virtualThreadsEnabled,
        int tomcatMaxThreads,
        int hikariMaximumPoolSize,
        int hikariMinimumIdle,
        long hikariConnectionTimeoutMs,
        String pinningMode,
        int fanoutPlatformPoolSize,
        String downstreamBaseUrl,
        ThreadInfo requestThread
) {
}
