package com.traya.intelligence.correlation;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Internal trigger for on-demand correlation — demos, debugging, and manual
 * re-analysis. Detection (#10) invokes the engine in-process; this is not a
 * public surface (api-bff owns end-user auth).
 */
@RestController
class CorrelationController {

    record CorrelateRequest(String tenant, String service, String signalName, Long onsetMillis) {}

    private final CorrelationEngine engine;

    CorrelationController(CorrelationEngine engine) {
        this.engine = engine;
    }

    @PostMapping("/api/v1/correlate")
    CorrelationResult correlate(@RequestBody CorrelateRequest request) {
        if (request.tenant() == null || request.service() == null || request.signalName() == null) {
            throw new IllegalArgumentException("tenant, service, and signalName are required");
        }
        long onset = request.onsetMillis() == null ? System.currentTimeMillis() : request.onsetMillis();
        return engine.correlate(new Symptom(request.tenant(), request.service(), request.signalName(), onset));
    }
}
