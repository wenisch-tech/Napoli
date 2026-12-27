package tech.wenisch.napoli.model;

import java.util.Locale;

public enum Protocol {
    TCP, UDP, SCTP;

    /** Kubernetes defaults a missing protocol to TCP. Returns null for protocols without ports. */
    public static Protocol parse(String value) {
        if (value == null || value.isBlank()) {
            return TCP;
        }
        return switch (value.toUpperCase(Locale.ROOT)) {
            case "TCP", "6" -> TCP;
            case "UDP", "17" -> UDP;
            case "SCTP", "132" -> SCTP;
            default -> null;
        };
    }
}
