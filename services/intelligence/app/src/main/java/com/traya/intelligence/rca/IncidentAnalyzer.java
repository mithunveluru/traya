package com.traya.intelligence.rca;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traya.intelligence.correlation.CorrelationEngine;
import com.traya.intelligence.correlation.Evidence;
import com.traya.intelligence.correlation.Symptom;
import com.traya.schema.Topics;
import com.traya.schema.avro.IncidentEvent;
import com.traya.schema.avro.IncidentEventKind;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * incidents.events → correlation → ranked RCA persisted with its evidence
 * DAG (ARCHITECTURE §2.2 analysis flow). UPDATED events re-run analysis, so
 * late-attaching signals incrementally refresh the conclusion; every run is
 * a new versioned analysis_results row. Offsets commit only after
 * persistence — an intelligence outage delays RCA, never loses it.
 *
 * <p>The analysis, its evidence and its outbox event commit in one
 * transaction, so a partially written conclusion never gets announced.
 */
@Component
class IncidentAnalyzer implements SmartLifecycle, Runnable, HealthIndicator {

    private static final Logger log = LoggerFactory.getLogger(IncidentAnalyzer.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long MAX_BACKOFF_MILLIS = 30_000;

    private final KafkaConsumer<byte[], byte[]> consumer;
    private final KafkaAvroDeserializer deserializer;
    private final CorrelationEngine engine;
    private final RootCauseRanker ranker;
    private final JdbcTemplate jdbc;
    private final com.traya.intelligence.notify.IncidentOutbox outbox;
    private final TransactionTemplate transactions;
    private final Counter analyses;
    private final Counter skipped;
    private final Timer analysisTimer;
    private final MeterRegistry meterRegistry;
    private final Thread thread = new Thread(this, "incident-analyzer");
    private volatile boolean running;

    IncidentAnalyzer(
            @Value("${traya.kafka.bootstrap-servers}") String bootstrapServers,
            @Value("${traya.schema-registry.url}") String schemaRegistryUrl,
            CorrelationEngine engine,
            RootCauseRanker ranker,
            JdbcTemplate jdbc,
            com.traya.intelligence.notify.IncidentOutbox outbox,
            TransactionTemplate transactions,
            MeterRegistry meterRegistry) {
        this.engine = engine;
        this.ranker = ranker;
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.transactions = transactions;
        this.deserializer = new KafkaAvroDeserializer();
        this.deserializer.configure(
                Map.of(
                        KafkaAvroDeserializerConfig.SCHEMA_REGISTRY_URL_CONFIG,
                        schemaRegistryUrl,
                        KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG,
                        true),
                false);
        this.consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                bootstrapServers,
                ConsumerConfig.GROUP_ID_CONFIG,
                "intelligence-rca",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
                false,
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
                org.apache.kafka.common.serialization.ByteArrayDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
                org.apache.kafka.common.serialization.ByteArrayDeserializer.class));
        this.meterRegistry = meterRegistry;
        this.analyses = Counter.builder("traya_rca_analyses_total").register(meterRegistry);
        this.skipped = Counter.builder("traya_rca_analyses_skipped_total").register(meterRegistry);
        this.analysisTimer = Timer.builder("traya_rca_analysis_seconds").register(meterRegistry);
    }

    @Override
    public void run() {
        long backoffMillis = 1_000;
        try {
            consumer.subscribe(List.of(Topics.INCIDENTS));
            while (running) {
                ConsumerRecords<byte[], byte[]> records = consumer.poll(Duration.ofMillis(500));
                if (records.isEmpty()) {
                    continue;
                }
                try {
                    records.forEach(this::process);
                    consumer.commitSync();
                    backoffMillis = 1_000;
                } catch (org.springframework.dao.DataAccessException storeFailure) {
                    log.warn(
                            "analysis persistence failed, replaying after {}ms: {}",
                            backoffMillis,
                            storeFailure.toString());
                    for (TopicPartition partition : records.partitions()) {
                        consumer.seek(
                                partition, records.records(partition).get(0).offset());
                    }
                    sleep(backoffMillis);
                    backoffMillis = Math.min(backoffMillis * 2, MAX_BACKOFF_MILLIS);
                }
            }
        } catch (WakeupException e) {
            if (running) {
                throw e;
            }
        } finally {
            consumer.close();
        }
    }

    private void process(ConsumerRecord<byte[], byte[]> record) {
        IncidentEvent event;
        try {
            event = (IncidentEvent) deserializer.deserialize(record.topic(), record.value());
        } catch (RuntimeException poison) {
            log.warn("unreadable incident event at offset {}", record.offset());
            return;
        }
        if (event.getKind() != IncidentEventKind.OPENED && event.getKind() != IncidentEventKind.UPDATED) {
            return;
        }
        // assigning or annotating is bookkeeping, not evidence, so it must not re-run rca
        if (event.getDetail().keySet().stream()
                .anyMatch(key -> com.traya.intelligence.incident.IncidentLifecycle.LIFECYCLE.contentEquals(key))) {
            return;
        }
        try {
            Symptom symptom = symptomFor(event);
            if (symptom == null) {
                return;
            }
            String incidentId = event.getIncidentId().toString();
            jdbc.update(
                    "UPDATE incidents SET status = 'correlating', updated_at = now()"
                            + " WHERE id = ? AND status IN ('open', 'analyzed')",
                    incidentId);
            RcaResult rca = analysisTimer.record(() -> ranker.rank(engine.correlate(symptom)));
            transactions.executeWithoutResult(status -> persist(incidentId, symptom.tenantId(), rca));
            analyses.increment();
            for (String source : rca.degradedSources()) {
                meterRegistry
                        .counter("traya_correlation_degraded_total", "source", source)
                        .increment();
            }
        } catch (org.springframework.dao.DataAccessException storeFailure) {
            // transient: propagate so the whole batch replays, offsets uncommitted
            throw storeFailure;
        } catch (RuntimeException failed) {
            // bad data must not kill the loop: skip this one, keep analysing the rest
            skipped.increment();
            log.error("analysis failed for {}, skipping", event.getIncidentId(), failed);
        }
    }

    /**
     * Chooses the perspective the incident is analysed from — the incident's
     * <b>victim</b>, not whichever series happened to breach first.
     *
     * <p>Causes are found downstream: correlation searches a service's providers.
     * Detection is a race, so a failing dependency's own metric can trip before
     * the user-facing symptom it causes; analysing from that leaf asks "what
     * broke Redis?", which has no downstream answer and inverts the story.
     * Grouping has already labelled the consumer-ward service the victim, so
     * analysing from there points the search back down the dependency chain.
     */
    Symptom symptomFor(IncidentEvent event) {
        String tenantId = event.getTenantId().toString();
        String incidentId = event.getIncidentId().toString();

        var victims = jdbc.queryForList(
                "SELECT s.name AS service, ie.detail, extract(epoch FROM i.onset_at) * 1000 AS onset"
                        + " FROM incidents i"
                        + " JOIN incident_services isv ON isv.incident_id = i.id AND isv.role = 'victim'"
                        + " JOIN services s ON s.id = isv.service_id"
                        + " JOIN incident_events ie ON ie.incident_id = i.id AND ie.service_name = s.name"
                        + "   AND ie.event_type IN ('detect', 'attach')"
                        + " WHERE i.id = ? ORDER BY ie.seq LIMIT 1",
                incidentId);
        if (!victims.isEmpty()) {
            Map<String, Object> row = victims.get(0);
            String signal = signalFrom(String.valueOf(row.get("detail")));
            if (signal != null) {
                return new Symptom(
                        tenantId, String.valueOf(row.get("service")), signal, ((Number) row.get("onset")).longValue());
            }
        }

        // fallback: the signal the incident opened on
        Map<String, String> detail = new java.util.HashMap<>();
        event.getDetail().forEach((k, v) -> detail.put(k.toString(), v.toString()));
        if (detail.containsKey("signal") && detail.containsKey("onset_millis")) {
            return new Symptom(
                    tenantId, detail.get("service"), detail.get("signal"), Long.parseLong(detail.get("onset_millis")));
        }
        var rows = jdbc.queryForList(
                "SELECT ie.service_name, i.title, extract(epoch FROM i.onset_at) * 1000 AS onset"
                        + " FROM incidents i JOIN incident_events ie ON ie.incident_id = i.id"
                        + " WHERE i.id = ? AND ie.event_type = 'detect' ORDER BY ie.seq LIMIT 1",
                incidentId);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> row = rows.get(0);
        // title is "<metric> anomaly on <service>"
        String metric = String.valueOf(row.get("title")).split(" anomaly on ")[0];
        return new Symptom(
                tenantId, String.valueOf(row.get("service_name")), metric, ((Number) row.get("onset")).longValue());
    }

    /** Timeline details read "{@code <metric> z=±N (rule)}", optionally role-suffixed. */
    private static String signalFrom(String detail) {
        int marker = detail.indexOf(" z=");
        return marker > 0 ? detail.substring(0, marker) : null;
    }

    private void persist(String incidentId, String tenantId, RcaResult rca) {
        String analysisId = "ana_" + HexFormat.of().toHexDigits(RANDOM.nextLong(), 12);
        jdbc.update(
                "INSERT INTO analysis_results (id, incident_id, engine_version, candidates, confidence)"
                        + " VALUES (?, ?, ?, ?::jsonb, ?)",
                analysisId,
                incidentId,
                rca.engineVersion(),
                candidatesJson(rca),
                rca.confidence());
        for (RcaResult.RankedCandidate candidate : rca.candidates()) {
            for (Evidence evidence : candidate.scored().evidence()) {
                insertEvidence(analysisId, evidence);
            }
        }
        for (Evidence negative : rca.negativeEvidence()) {
            insertEvidence(analysisId, negative);
        }
        jdbc.update("UPDATE incidents SET status = 'analyzed', updated_at = now() WHERE id = ?", incidentId);
        String summary = String.format(
                Locale.ROOT, "%s — confidence %s (%.2f)", rca.topHypothesis(), rca.confidenceLabel(), rca.confidence());
        jdbc.update(
                "INSERT INTO incident_events (incident_id, seq, ts, event_type, service_name, detail)"
                        + " SELECT ?, coalesce(max(seq), 0) + 1, now(), 'analyze', NULL, ? FROM incident_events"
                        + " WHERE incident_id = ?",
                incidentId,
                summary,
                incidentId);
        outbox.record(
                tenantId,
                incidentId,
                IncidentEventKind.ANALYZED,
                Map.of(
                        "analysis_id", analysisId,
                        "hypothesis", rca.topHypothesis(),
                        "confidence", Double.toString(rca.confidence()),
                        "confidence_label", rca.confidenceLabel()));
        log.info("incident {} analyzed: {}", incidentId, summary);
    }

    private void insertEvidence(String analysisId, Evidence evidence) {
        jdbc.update(
                "INSERT INTO evidence (analysis_id, evidence_type, weight, ref, detail) VALUES (?, ?, ?, ?, ?)",
                analysisId,
                evidence.type().name().toLowerCase(Locale.ROOT),
                evidence.weight(),
                evidence.ref(),
                evidence.description());
    }

    private String candidatesJson(RcaResult rca) {
        try {
            return JSON.writeValueAsString(rca);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("rca result not serializable", e);
        }
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running = false;
        }
    }

    @Override
    public void start() {
        running = true;
        thread.setUncaughtExceptionHandler((t, e) -> log.error("consumer thread {} died", t.getName(), e));
        thread.start();
    }

    /** A dead consumer means RCA silently stopped; readiness must reflect that. */
    @Override
    public Health health() {
        return running && !thread.isAlive()
                ? Health.down().withDetail("thread", thread.getName()).build()
                : Health.up().build();
    }

    @Override
    public void stop() {
        running = false;
        consumer.wakeup();
        try {
            thread.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
