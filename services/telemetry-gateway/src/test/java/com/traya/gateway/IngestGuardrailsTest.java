package com.traya.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

/** Auth, validation, and shedding behavior that must hold before anything reaches Kafka. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"traya.gateway.max-in-flight=0", "traya.gateway.grpc-port=0"})
class IngestGuardrailsTest {

    private static final String VALID_SIGNAL =
            """
            [{"serviceName":"checkout","name":"latency","timestampUnixNano":1737045600000000000,"value":1.0}]
            """;

    @Autowired
    private WebTestClient client;

    @Test
    void missingTokenIsUnauthorizedWithEnvelope() {
        client.post()
                .uri("/telemetry/metrics")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(VALID_SIGNAL)
                .exchange()
                .expectStatus()
                .isUnauthorized()
                .expectBody()
                .jsonPath("$.error.code")
                .isEqualTo("UNAUTHENTICATED")
                .jsonPath("$.error.request_id")
                .isNotEmpty();
    }

    @Test
    void invalidPayloadIsRejectedWithEnvelope() {
        client.post()
                .uri("/telemetry/metrics")
                .header("Authorization", "Bearer local-dev-token")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("[{\"name\":\"missing-service\",\"timestampUnixNano\":1}]")
                .exchange()
                .expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.error.code")
                .isEqualTo("INVALID_PAYLOAD");
    }

    @Test
    void unknownTelemetryTypeIsRejected() {
        client.post()
                .uri("/telemetry/bogus")
                .header("Authorization", "Bearer local-dev-token")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(VALID_SIGNAL)
                .exchange()
                .expectStatus()
                .isBadRequest();
    }

    // max-in-flight=0: every signal sheds, the gateway answers 429 instead of buffering
    @Test
    void overloadShedsWithTooManyRequests() {
        client.post()
                .uri("/telemetry/metrics")
                .header("Authorization", "Bearer local-dev-token")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(VALID_SIGNAL)
                .exchange()
                .expectStatus()
                .isEqualTo(429)
                .expectBody()
                .jsonPath("$.shed")
                .isEqualTo(1);
    }
}
