package com.traya.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class TenantTokenResolverTest {

    @Test
    void parsesSpecAndResolvesTokens() {
        TenantTokenResolver resolver = TenantTokenResolver.fromSpec("tok-a=acme, tok-b=globex");
        assertEquals(Optional.of("acme"), resolver.tenantFor("tok-a"));
        assertEquals(Optional.of("globex"), resolver.tenantFor("tok-b"));
        assertTrue(resolver.tenantFor("unknown").isEmpty());
        assertTrue(resolver.tenantFor(null).isEmpty());
    }

    @Test
    void blankSpecResolvesNothing() {
        assertTrue(TenantTokenResolver.fromSpec("").tenantFor("any").isEmpty());
        assertTrue(TenantTokenResolver.fromSpec(null).tenantFor("any").isEmpty());
    }

    @Test
    void malformedSpecIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> TenantTokenResolver.fromSpec("no-separator"));
        assertThrows(IllegalArgumentException.class, () -> TenantTokenResolver.fromSpec("token="));
    }
}
