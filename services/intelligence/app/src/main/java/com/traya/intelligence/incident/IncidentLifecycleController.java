package com.traya.intelligence.incident;

import com.traya.intelligence.AuthContext;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Responder actions on an incident. Internal surface; api-bff fronts it for
 * humans and enforces the responder role before forwarding.
 */
@RestController
class IncidentLifecycleController {

    record AssignRequest(String assignee) {}

    record AnnotationRequest(String body) {}

    private final IncidentLifecycle lifecycle;
    private final Postmortems postmortems;

    IncidentLifecycleController(IncidentLifecycle lifecycle, Postmortems postmortems) {
        this.lifecycle = lifecycle;
        this.postmortems = postmortems;
    }

    @PostMapping("/api/v1/incidents/{id}/ack")
    Map<String, Object> acknowledge(@PathVariable String id, Authentication auth) {
        boolean changed = lifecycle.acknowledge(AuthContext.tenant(auth), id, AuthContext.actor(auth));
        return Map.of("acknowledged", true, "changed", changed);
    }

    @PostMapping("/api/v1/incidents/{id}/assign")
    Map<String, Object> assign(@PathVariable String id, @RequestBody AssignRequest request, Authentication auth) {
        lifecycle.assign(AuthContext.tenant(auth), id, request.assignee(), AuthContext.actor(auth));
        return Map.of("assignee", request.assignee());
    }

    @PostMapping("/api/v1/incidents/{id}/annotations")
    ResponseEntity<Void> annotate(
            @PathVariable String id, @RequestBody AnnotationRequest request, Authentication auth) {
        lifecycle.annotate(AuthContext.tenant(auth), id, request.body(), AuthContext.actor(auth));
        return ResponseEntity.status(201).build();
    }

    @GetMapping("/api/v1/incidents/{id}/annotations")
    Map<String, Object> annotations(@PathVariable String id, Authentication auth) {
        List<Map<String, Object>> notes = lifecycle.annotations(AuthContext.tenant(auth), id);
        return Map.of("data", notes);
    }

    @PostMapping("/api/v1/incidents/{id}/resolve")
    Map<String, Object> resolve(@PathVariable String id, Authentication auth) {
        boolean changed = lifecycle.resolve(AuthContext.tenant(auth), id, AuthContext.actor(auth));
        return Map.of("resolved", true, "changed", changed);
    }

    @PostMapping("/api/v1/incidents/{id}/reopen")
    Map<String, Object> reopen(@PathVariable String id, Authentication auth) {
        lifecycle.reopen(AuthContext.tenant(auth), id, AuthContext.actor(auth));
        return Map.of("reopened", true);
    }

    @GetMapping(value = "/api/v1/incidents/{id}/postmortem", produces = MediaType.TEXT_MARKDOWN_VALUE)
    String postmortem(@PathVariable String id, Authentication auth) {
        return postmortems.render(AuthContext.tenant(auth), id);
    }
}
