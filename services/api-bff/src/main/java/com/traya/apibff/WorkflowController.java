package com.traya.apibff;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

/**
 * The responder and configuration surface, proxied to intelligence — which
 * owns every control-plane write (ARCHITECTURE §2.3).
 *
 * <p>Roles are enforced here, at the edge: responders act on incidents, admins
 * change where notifications go. The caller's token rides along, so
 * intelligence authenticates the hop and derives the tenant itself.
 */
@RestController
class WorkflowController {

    private final RestClient intelligence;

    WorkflowController(RestClient intelligence) {
        this.intelligence = intelligence;
    }

    @PostMapping("/api/v1/incidents/{id}/ack")
    JsonNode acknowledge(Authentication auth, @PathVariable String id) {
        AuthContext.requireResponder(auth);
        return post("/api/v1/incidents/{id}/ack", null, id);
    }

    @PostMapping("/api/v1/incidents/{id}/assign")
    JsonNode assign(Authentication auth, @PathVariable String id, @RequestBody String body) {
        AuthContext.requireResponder(auth);
        return post("/api/v1/incidents/{id}/assign", body, id);
    }

    @PostMapping("/api/v1/incidents/{id}/annotations")
    ResponseEntity<Void> annotate(Authentication auth, @PathVariable String id, @RequestBody String body) {
        AuthContext.requireResponder(auth);
        post("/api/v1/incidents/{id}/annotations", body, id);
        return ResponseEntity.status(201).build();
    }

    @GetMapping("/api/v1/incidents/{id}/annotations")
    JsonNode annotations(Authentication auth, @PathVariable String id) {
        AuthContext.tenant(auth);
        return get("/api/v1/incidents/{id}/annotations", id);
    }

    @PostMapping("/api/v1/incidents/{id}/resolve")
    JsonNode resolve(Authentication auth, @PathVariable String id) {
        AuthContext.requireResponder(auth);
        return post("/api/v1/incidents/{id}/resolve", null, id);
    }

    @PostMapping("/api/v1/incidents/{id}/reopen")
    JsonNode reopen(Authentication auth, @PathVariable String id) {
        AuthContext.requireResponder(auth);
        return post("/api/v1/incidents/{id}/reopen", null, id);
    }

    @GetMapping(value = "/api/v1/incidents/{id}/postmortem", produces = MediaType.TEXT_MARKDOWN_VALUE)
    String postmortem(Authentication auth, @PathVariable String id) {
        AuthContext.tenant(auth);
        return intelligence
                .get()
                .uri("/api/v1/incidents/{id}/postmortem", id)
                .accept(MediaType.TEXT_MARKDOWN)
                .retrieve()
                .body(String.class);
    }

    @PutMapping("/api/v1/services/{name}/owner")
    JsonNode setOwner(Authentication auth, @PathVariable String name, @RequestBody String body) {
        AuthContext.requireAdmin(auth);
        return intelligence
                .put()
                .uri("/api/v1/services/{name}/owner", name)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(JsonNode.class);
    }

    @GetMapping("/api/v1/services/{name}/owner")
    JsonNode owner(Authentication auth, @PathVariable String name) {
        AuthContext.tenant(auth);
        return get("/api/v1/services/{name}/owner", name);
    }

    @PostMapping("/api/v1/webhooks")
    JsonNode createWebhook(Authentication auth, @RequestBody String body) {
        AuthContext.requireAdmin(auth);
        return post("/api/v1/webhooks", body);
    }

    @GetMapping("/api/v1/webhooks")
    JsonNode listWebhooks(Authentication auth) {
        AuthContext.requireAdmin(auth);
        return get("/api/v1/webhooks");
    }

    @DeleteMapping("/api/v1/webhooks/{id}")
    ResponseEntity<Void> disableWebhook(Authentication auth, @PathVariable String id) {
        AuthContext.requireAdmin(auth);
        intelligence.delete().uri("/api/v1/webhooks/{id}", id).retrieve().toBodilessEntity();
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/v1/suppressions")
    JsonNode createSuppression(Authentication auth, @RequestBody String body) {
        AuthContext.requireResponder(auth);
        return post("/api/v1/suppressions", body);
    }

    @GetMapping("/api/v1/suppressions")
    JsonNode listSuppressions(Authentication auth) {
        AuthContext.tenant(auth);
        return get("/api/v1/suppressions");
    }

    @DeleteMapping("/api/v1/suppressions/{id}")
    ResponseEntity<Void> deleteSuppression(Authentication auth, @PathVariable String id) {
        AuthContext.requireResponder(auth);
        intelligence.delete().uri("/api/v1/suppressions/{id}", id).retrieve().toBodilessEntity();
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/v1/deliveries")
    JsonNode deliveries(
            Authentication auth,
            @RequestParam(required = false) String incident,
            @RequestParam(defaultValue = "25") int limit) {
        AuthContext.requireResponder(auth);
        return intelligence
                .get()
                .uri(builder -> builder.path("/api/v1/deliveries")
                        .queryParamIfPresent("incident", java.util.Optional.ofNullable(incident))
                        .queryParam("limit", limit)
                        .build())
                .retrieve()
                .body(JsonNode.class);
    }

    private JsonNode get(String path, Object... args) {
        return intelligence.get().uri(path, args).retrieve().body(JsonNode.class);
    }

    private JsonNode post(String path, String body, Object... args) {
        var request = intelligence.post().uri(path, args).header("Content-Type", "application/json");
        return (body == null ? request.body("{}") : request.body(body))
                .retrieve()
                .body(JsonNode.class);
    }
}
