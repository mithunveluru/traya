package com.traya.intelligence;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.security.TokenMint;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.ResponseEntity;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "traya.auth.secret=" + TokenMint.TEST_SECRET)
class HealthEndpointTest {

    @Autowired
    private TestRestTemplate rest;

    // liveness must not depend on postgres or redis
    @Test
    void livenessIsUpWithoutDependencies() {
        ResponseEntity<String> response = rest.getForEntity("/health", String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).contains("UP");
    }

    // a dead consumer must be able to fail readiness, so each is wired in and alive at startup
    @Test
    void readinessWatchesEveryConsumerThread() {
        String body =
                rest.getForEntity("/actuator/health/readiness", String.class).getBody();
        assertThat(body)
                .contains("\"incidentAnalyzer\":{\"status\":\"UP\"}")
                .contains("\"changeEventsConsumer\":{\"status\":\"UP\"}")
                .contains("\"traceStreamConsumer\":{\"status\":\"UP\"}");
    }
}
