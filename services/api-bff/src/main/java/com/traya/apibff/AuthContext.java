package com.traya.apibff;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;

/** Tenant scope derives from token claims, never the request path (§9). */
final class AuthContext {

    private AuthContext() {}

    static String tenant(Authentication authentication) {
        String tenant = ((Jwt) authentication.getPrincipal()).getClaimAsString("tenant");
        if (tenant == null || tenant.isBlank()) {
            throw new AccessDeniedException("token has no tenant claim");
        }
        return tenant;
    }

    static void requireResponder(Authentication authentication) {
        boolean allowed = authentication.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_responder")
                        || a.getAuthority().equals("ROLE_admin"));
        if (!allowed) {
            throw new AccessDeniedException("requires responder role");
        }
    }

    /** Changing where notifications go is an admin action, not a responder one. */
    static void requireAdmin(Authentication authentication) {
        boolean allowed = authentication.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_admin"));
        if (!allowed) {
            throw new AccessDeniedException("requires admin role");
        }
    }
}
