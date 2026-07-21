package com.traya.apibff.stream;

import java.net.URI;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * WS /api/v1/stream/incidents?token=… — browsers cannot set headers on a
 * WebSocket, so the JWT rides a query param and is validated at handshake.
 */
@Configuration
@EnableWebSocket
class WsConfig implements WebSocketConfigurer {

    private final IncidentStreamHandler handler;
    private final JwtDecoder jwtDecoder;
    private final String[] allowedOrigins;

    WsConfig(
            IncidentStreamHandler handler,
            JwtDecoder jwtDecoder,
            @Value("${traya.ws.allowed-origins:*}") String[] allowedOrigins) {
        this.handler = handler;
        this.jwtDecoder = jwtDecoder;
        this.allowedOrigins = allowedOrigins;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/api/v1/stream/incidents")
                .addInterceptors(new TokenHandshakeInterceptor())
                .setAllowedOriginPatterns(allowedOrigins);
    }

    private final class TokenHandshakeInterceptor implements HandshakeInterceptor {
        @Override
        public boolean beforeHandshake(
                ServerHttpRequest request,
                ServerHttpResponse response,
                WebSocketHandler wsHandler,
                Map<String, Object> attributes) {
            URI uri = request.getURI();
            String token =
                    UriComponentsBuilder.fromUri(uri).build().getQueryParams().getFirst("token");
            if (token == null || token.isBlank()) {
                return false;
            }
            try {
                Jwt jwt = jwtDecoder.decode(token);
                String tenant = jwt.getClaimAsString("tenant");
                if (tenant == null || tenant.isBlank()) {
                    return false;
                }
                attributes.put("tenant", tenant);
                return true;
            } catch (JwtException e) {
                return false;
            }
        }

        @Override
        public void afterHandshake(
                ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler, Exception ex) {}
    }
}
