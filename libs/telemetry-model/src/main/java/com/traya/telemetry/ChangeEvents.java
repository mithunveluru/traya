package com.traya.telemetry;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Deterministic ids and fallback idempotency keys for change events. */
public final class ChangeEvents {

    private ChangeEvents() {}

    /** Stable id derived from the idempotency key, so gateway and consumer agree without coordination. */
    public static String idFor(String idempotencyKey) {
        return "evt_" + hash(idempotencyKey);
    }

    /** Fallback key when the sender does not provide one. */
    public static String idempotencyKey(
            String tenantId, String service, String eventType, String version, long occurredAtMillis) {
        return String.join(
                ":", tenantId, service, eventType, version == null ? "" : version, Long.toString(occurredAtMillis));
    }

    private static String hash(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)), 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("sha-256 unavailable", e);
        }
    }
}
