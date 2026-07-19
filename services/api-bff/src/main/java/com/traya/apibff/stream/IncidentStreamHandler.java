package com.traya.apibff.stream;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/** Tenant-scoped fan-out of live incident events to connected dashboards. */
@Component
public class IncidentStreamHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(IncidentStreamHandler.class);

    private final Map<String, Set<WebSocketSession>> sessionsByTenant = new ConcurrentHashMap<>();

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        String tenant = (String) session.getAttributes().get("tenant");
        sessionsByTenant
                .computeIfAbsent(tenant, t -> ConcurrentHashMap.newKeySet())
                .add(session);
        log.info("incident stream connected for tenant {}", tenant);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        String tenant = (String) session.getAttributes().get("tenant");
        Set<WebSocketSession> sessions = sessionsByTenant.get(tenant);
        if (sessions != null) {
            sessions.remove(session);
        }
    }

    public void broadcast(String tenant, String json) {
        Set<WebSocketSession> sessions = sessionsByTenant.getOrDefault(tenant, Set.of());
        for (WebSocketSession session : sessions) {
            try {
                session.sendMessage(new TextMessage(json));
            } catch (IOException | IllegalStateException e) {
                // a dead session is the client's problem; drop it and move on
                sessions.remove(session);
            }
        }
    }
}
