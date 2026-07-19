package com.traya.apibff;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

/** The graph lives in-memory in intelligence; the bff adds auth + tenant scoping. */
@RestController
class DependencyProxyController {

    private final RestClient intelligence;

    DependencyProxyController(RestClient intelligence) {
        this.intelligence = intelligence;
    }

    @GetMapping("/api/v1/dependencies")
    JsonNode dependencies(Authentication auth) {
        return intelligence
                .get()
                .uri("/api/v1/dependencies?tenant={tenant}", AuthContext.tenant(auth))
                .retrieve()
                .body(JsonNode.class);
    }
}
