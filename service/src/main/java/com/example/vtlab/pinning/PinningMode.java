package com.example.vtlab.pinning;

import java.util.Locale;

public enum PinningMode {
    NONE,
    SYNCHRONIZED,
    REENTRANT_LOCK,
    NATIVE;

    public String wireName() {
        return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    public static PinningMode parse(String raw) {
        String normalized = raw.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        return switch (normalized) {
            case "none", "off" -> NONE;
            case "synchronized", "sync" -> SYNCHRONIZED;
            case "reentrant-lock", "reentrant", "lock" -> REENTRANT_LOCK;
            case "native" -> NATIVE;
            default -> throw new IllegalArgumentException(
                    "pinning must be none, synchronized, reentrant-lock, or native");
        };
    }
}
