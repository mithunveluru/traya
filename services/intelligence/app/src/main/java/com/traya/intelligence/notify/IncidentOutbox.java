package com.traya.intelligence.notify;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traya.schema.avro.IncidentEventKind;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The write side of the transactional outbox.
 *
 * <p>Callers record events inside the same transaction that changes the
 * incident, so an event can never describe a transaction that rolled back.
 * {@link OutboxRelay} does the publishing afterwards.
 */
@Component
public class IncidentOutbox {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;

    IncidentOutbox(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Records one incident lifecycle event for later publication.
     *
     * <p>Must be called inside the transaction that persists the change it
     * describes.
     *
     * @param tenantId owning tenant
     * @param incidentId incident the event belongs to
     * @param kind lifecycle transition
     * @param detail transition context, rendered into the webhook payload
     */
    public void record(String tenantId, String incidentId, IncidentEventKind kind, Map<String, String> detail) {
        jdbc.update(
                "INSERT INTO incident_outbox (tenant_id, incident_id, kind, detail) VALUES (?, ?, ?, ?::jsonb)",
                tenantId,
                incidentId,
                kind.name(),
                json(detail));
    }

    private static String json(Map<String, String> detail) {
        try {
            return JSON.writeValueAsString(detail);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("outbox detail is not serializable", e);
        }
    }
}
