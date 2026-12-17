package com.example.vtlab.web;

public record PinningResponse(String mode, int delayMs, ThreadInfo thread) {
}
