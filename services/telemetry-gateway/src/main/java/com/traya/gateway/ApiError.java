package com.traya.gateway;

import java.util.Map;

/** The standard error envelope: {"error": {"code", "message", "request_id"}}. */
public record ApiError(Map<String, String> error) {

    public static ApiError of(String code, String message, String requestId) {
        return new ApiError(Map.of("code", code, "message", message, "request_id", requestId == null ? "" : requestId));
    }
}
