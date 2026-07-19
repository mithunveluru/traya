package com.traya.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traya.security.TenantTokenResolver;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/** Rejects unauthenticated ingest requests; resolves the tenant for everything downstream. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
class TenantAuthWebFilter implements WebFilter {

    static final String TENANT_ATTRIBUTE = "traya.tenant";
    private static final String BEARER = "Bearer ";

    private final TenantTokenResolver resolver;
    private final ObjectMapper mapper;

    TenantAuthWebFilter(GatewayProperties properties, ObjectMapper mapper) {
        this.resolver = TenantTokenResolver.fromSpec(properties.authTokens());
        this.mapper = mapper;
    }

    static String tenant(ServerWebExchange exchange) {
        return exchange.getRequiredAttribute(TENANT_ATTRIBUTE);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        boolean ingestPath = path.startsWith("/v1/")
                || path.startsWith("/telemetry/")
                || path.equals("/api/v1/write")
                || path.equals("/api/v1/events");
        if (!ingestPath) {
            return chain.filter(exchange);
        }
        Optional<String> tenant = resolver.tenantFor(bearerToken(exchange));
        if (tenant.isEmpty()) {
            return unauthorized(exchange);
        }
        exchange.getAttributes().put(TENANT_ATTRIBUTE, tenant.get());
        return chain.filter(exchange);
    }

    private String bearerToken(ServerWebExchange exchange) {
        String header = exchange.getRequest().getHeaders().getFirst("Authorization");
        return header != null && header.startsWith(BEARER) ? header.substring(BEARER.length()) : null;
    }

    private Mono<Void> unauthorized(ServerWebExchange exchange) {
        exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String requestId = exchange.getResponse().getHeaders().getFirst(RequestIdWebFilter.HEADER);
        byte[] body;
        try {
            body = mapper.writeValueAsBytes(
                    ApiError.of("UNAUTHENTICATED", "missing or unknown ingest token", requestId));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            body = "{\"error\":{\"code\":\"UNAUTHENTICATED\"}}".getBytes(StandardCharsets.UTF_8);
        }
        DataBuffer buffer = exchange.getResponse().bufferFactory().wrap(body);
        return exchange.getResponse().writeWith(Mono.just(buffer));
    }
}
