package com.traya.gateway;

import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestIdWebFilter implements WebFilter {

    static final String HEADER = "X-Request-Id";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String id = exchange.getRequest().getHeaders().getFirst(HEADER);
        String requestId = id == null || id.isBlank() ? UUID.randomUUID().toString() : id;
        exchange.getResponse().getHeaders().set(HEADER, requestId);
        // mdc lost after async hops, otel context comes later
        MDC.put("request_id", requestId);
        return chain.filter(exchange)
                .contextWrite(ctx -> ctx.put("request_id", requestId))
                .doFinally(s -> MDC.remove("request_id"));
    }
}
