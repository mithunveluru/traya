package com.traya.intelligence.rca;

import com.traya.intelligence.AuthContext;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Engineer feedback on RCA verdicts — the calibration corpus that later
 * turns heuristic confidence into a learned one (ADR-6). Internal surface;
 * api-bff fronts it for humans with auth (#12).
 */
@RestController
class RcaFeedbackController {

    private static final Set<String> VERDICTS = Set.of("correct", "partially_correct", "incorrect");

    record FeedbackRequest(String verdict, String comment, String createdBy) {}

    private final JdbcTemplate jdbc;
    private final Clock clock;

    RcaFeedbackController(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @PostMapping("/api/v1/incidents/{id}/feedback")
    ResponseEntity<Void> feedback(@PathVariable String id, @RequestBody FeedbackRequest request, Authentication auth) {
        if (request.verdict() == null || !VERDICTS.contains(request.verdict())) {
            throw new IllegalArgumentException("verdict must be one of " + VERDICTS);
        }
        // the tenant filter is the isolation boundary, not the incident id alone
        List<String> analyses = jdbc.queryForList(
                "SELECT a.id FROM analysis_results a JOIN incidents i ON i.id = a.incident_id"
                        + " WHERE a.incident_id = ? AND i.tenant_id = ? ORDER BY a.created_at DESC LIMIT 1",
                String.class,
                id,
                AuthContext.tenant(auth));
        if (analyses.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        jdbc.update(
                "INSERT INTO rca_feedback (incident_id, analysis_id, verdict, comment, created_by, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?)",
                id,
                analyses.get(0),
                request.verdict(),
                request.comment(),
                request.createdBy() == null ? "anonymous" : request.createdBy(),
                Timestamp.from(clock.instant()));
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }
}
