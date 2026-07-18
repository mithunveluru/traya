package com.traya.telemetry;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.stream.Collectors;

public final class IdempotencyKeys {

    private IdempotencyKeys() {}

    // full nano timestamp so distinct points never collide
    public static String forSignal(Signal s) {
        return switch (s.type()) {
            case METRIC ->
                String.join(
                        ":",
                        s.tenantId(),
                        s.serviceName(),
                        s.name(),
                        Long.toString(s.timestampUnixNano()),
                        sortedAttributes(s));
            case LOG ->
                String.join(
                        ":",
                        s.tenantId(),
                        s.serviceName(),
                        Long.toString(s.timestampUnixNano()),
                        hash(s.body() == null ? "" : s.body(), sortedAttributes(s)));
            case TRACE -> String.join(":", s.tenantId(), s.traceId(), s.spanId());
        };
    }

    private static String sortedAttributes(Signal s) {
        return s.attributes().entrySet().stream()
                .sorted(java.util.Map.Entry.comparingByKey())
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining(","));
    }

    // bounds key length, log bodies are unbounded
    private static String hash(String body, String attrs) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(body.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(attrs.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest(), 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("sha-256 unavailable", e);
        }
    }
}
