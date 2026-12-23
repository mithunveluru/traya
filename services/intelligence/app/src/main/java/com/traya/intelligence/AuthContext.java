package com.traya.intelligence;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;

/** Tenant scope derives from token claims, never the request (§9). */
public final class AuthContext {

    private AuthContext() {}

    public static String tenant(Authentication authentication) {
        String tenant = ((Jwt) authentication.getPrincipal()).getClaimAsString("tenant");
        if (tenant == null || tenant.isBlank()) {
            throw new AccessDeniedException("token has no tenant claim");
        }
        return tenant;
    }

    /** Who a lifecycle transition is attributed to; the audit trail is worthless without it. */
    public static String actor(Authentication authentication) {
        String subject = ((Jwt) authentication.getPrincipal()).getSubject();
        return subject == null || subject.isBlank() ? "unknown" : subject;
    }
}
