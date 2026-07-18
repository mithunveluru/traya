package com.traya.security;

import java.util.Map;
import java.util.Optional;

/** Maps static ingest tokens to tenant ids. Issued via config until real key management exists. */
public final class TenantTokenResolver {

    private final Map<String, String> tokenToTenant;

    public TenantTokenResolver(Map<String, String> tokenToTenant) {
        this.tokenToTenant = Map.copyOf(tokenToTenant);
    }

    /** Parses "token=tenant,token2=tenant2" (env-var friendly); blank spec means no tokens. */
    public static TenantTokenResolver fromSpec(String spec) {
        if (spec == null || spec.isBlank()) {
            return new TenantTokenResolver(Map.of());
        }
        Map<String, String> tokens = new java.util.HashMap<>();
        for (String pair : spec.split(",")) {
            int idx = pair.indexOf('=');
            if (idx <= 0 || idx == pair.length() - 1) {
                throw new IllegalArgumentException("auth token spec entries must be token=tenant");
            }
            tokens.put(pair.substring(0, idx).strip(), pair.substring(idx + 1).strip());
        }
        return new TenantTokenResolver(tokens);
    }

    public Optional<String> tenantFor(String token) {
        return Optional.ofNullable(token).map(tokenToTenant::get);
    }
}
