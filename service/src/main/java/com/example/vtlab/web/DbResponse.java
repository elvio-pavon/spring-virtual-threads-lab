package com.example.vtlab.web;

public record DbResponse(String note, int delayMs, String pinning, ThreadInfo thread) {
}
