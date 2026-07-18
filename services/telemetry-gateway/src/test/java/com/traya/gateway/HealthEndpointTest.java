package com.traya.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "traya.gateway.grpc-port=0")
class HealthEndpointTest {

    @Autowired
    private WebTestClient client;

    // liveness must not depend on kafka being reachable
    @Test
    void livenessIsUpWithoutDependencies() {
        client.get()
                .uri("/health")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.status")
                .isEqualTo("UP");
    }

    @Test
    void requestIdHeaderIsEchoed() {
        client.get()
                .uri("/health")
                .header("X-Request-Id", "req-123")
                .exchange()
                .expectHeader()
                .valueEquals("X-Request-Id", "req-123");
    }
}
