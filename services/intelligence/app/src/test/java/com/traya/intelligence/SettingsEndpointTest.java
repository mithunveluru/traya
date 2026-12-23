package com.traya.intelligence;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traya.security.TokenMint;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "traya.auth.secret=" + TokenMint.TEST_SECRET)
class SettingsEndpointTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private TestRestTemplate rest;

    @Test
    void settingsReportTheLiveWeightsAndRules() throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(TokenMint.mint(TokenMint.TEST_SECRET, "tnt_local", "viewer", 600_000));
        String body = rest.exchange("/api/v1/settings", HttpMethod.GET, new HttpEntity<>(headers), String.class)
                .getBody();
        JsonNode settings = JSON.readTree(body);

        assertThat(settings.path("engine_version").asText()).isEqualTo("rca-1.1.0");
        // the four terms sum to 1, which is what makes the score comparable across candidates
        JsonNode weights = settings.path("weights");
        double total = weights.path("temporal").asDouble()
                + weights.path("topological").asDouble()
                + weights.path("strength").asDouble()
                + weights.path("directionality").asDouble();
        assertThat(total).isEqualTo(1.0);

        JsonNode rules = settings.path("rules");
        assertThat(rules).isNotEmpty();
        assertThat(rules.path(0).path("name").asText()).isNotBlank();
        assertThat(rules.path(0).path("z").asDouble()).isGreaterThan(0);
        // the catch-all must stay last, since the first matching rule wins
        assertThat(rules.path(rules.size() - 1).path("metric").asText()).isEqualTo("*");
    }

    @Test
    void settingsRequireAuthentication() {
        assertThat(rest.getForEntity("/api/v1/settings", String.class)
                        .getStatusCode()
                        .value())
                .isEqualTo(401);
    }
}
