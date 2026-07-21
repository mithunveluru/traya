package com.traya.apibff;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

/** The graph lives in-memory in intelligence; the forwarded token scopes the tenant. */
@RestController
class DependencyProxyController {

    private final RestClient intelligence;

    DependencyProxyController(RestClient intelligence) {
        this.intelligence = intelligence;
    }

    @GetMapping("/api/v1/dependencies")
    JsonNode dependencies() {
        return intelligence.get().uri("/api/v1/dependencies").retrieve().body(JsonNode.class);
    }

    /** Live analysis configuration, owned by the intelligence tier that applies it. */
    @GetMapping("/api/v1/settings")
    JsonNode settings() {
        return intelligence.get().uri("/api/v1/settings").retrieve().body(JsonNode.class);
    }
}
