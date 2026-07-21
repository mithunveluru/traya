package com.traya.intelligence.correlation;

import com.traya.intelligence.AuthContext;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * On-demand correlation for debugging and manual re-analysis. Detection (#10)
 * invokes the engine in-process; this hop is authenticated and tenant-scoped
 * from the caller's token.
 */
@RestController
class CorrelationController {

    record CorrelateRequest(String service, String signalName, Long onsetMillis) {}

    private final CorrelationEngine engine;

    CorrelationController(CorrelationEngine engine) {
        this.engine = engine;
    }

    @PostMapping("/api/v1/correlate")
    CorrelationResult correlate(@RequestBody CorrelateRequest request, Authentication auth) {
        if (request.service() == null || request.signalName() == null) {
            throw new IllegalArgumentException("service and signalName are required");
        }
        long onset = request.onsetMillis() == null ? System.currentTimeMillis() : request.onsetMillis();
        return engine.correlate(new Symptom(AuthContext.tenant(auth), request.service(), request.signalName(), onset));
    }
}
