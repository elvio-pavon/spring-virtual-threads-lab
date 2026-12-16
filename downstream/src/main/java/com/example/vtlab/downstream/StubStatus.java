package com.example.vtlab.downstream;

public record StubStatus(int inFlight, int maxConcurrent, boolean virtualThreadsEnabled, ThreadInfo requestThread) {
}
