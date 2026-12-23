package com.traya.intelligence.rca;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.intelligence.correlation.Candidate;
import com.traya.intelligence.correlation.ChangeEventSource;
import com.traya.intelligence.correlation.DefaultCorrelationEngine;
import com.traya.intelligence.correlation.ErrorSpanSource;
import com.traya.intelligence.correlation.Evidence;
import com.traya.intelligence.correlation.RobustStats;
import com.traya.intelligence.correlation.ScoringWeights;
import com.traya.intelligence.correlation.SeriesStatsSource;
import com.traya.intelligence.correlation.Symptom;
import com.traya.intelligence.dependency.DependencyGraph;
import com.traya.intelligence.dependency.EdgeObservation;
import com.traya.intelligence.dependency.InMemoryDependencyGraph;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * THE GOLDEN INCIDENT (ARCHITECTURE §1.3): recorded checkout/payment world
 * state → the exact expected RCA. This test locks scorer + ranker together;
 * any change to weights, scoring shape, or ranking that alters the story
 * must consciously update these pinned expectations.
 */
class GoldenIncidentRegressionTest {

    private static final long ONSET = 1_737_045_720_000L; // 2025-01-16T10:02:00Z
    // the recent value is its own z
    private static final RobustStats.Baseline STANDARD = new RobustStats.Baseline(0, 1);
    private static final Symptom SYMPTOM = new Symptom("acme", "checkout", "http.server.duration.p99", ONSET);

    // recorded world: checkout → payment → db; deploy 2 min before onset;
    // payment pool z=+7, db latency z=+5; errors on the payment→db span; checkout cpu flat
    private static DefaultCorrelationEngine engine() {
        DependencyGraph graph = new InMemoryDependencyGraph();
        graph.observe(new EdgeObservation("acme", "checkout", "payment", ONSET, 40, false));
        graph.observe(new EdgeObservation("acme", "payment", "db:postgres", ONSET, 30, false));

        ChangeEventSource changes = (tenant, services, from, to) -> List.of(
                new ChangeEventSource.ChangeEvent("payment", "deploy", "v2.3.1", ONSET - 2 * 60_000, "evt_5561"));
        SeriesStatsSource series = (tenant, services, onset, lookback) -> List.of(
                new SeriesStatsSource.SeriesZ("payment", "db.pool.pending", 7.0, STANDARD, ONSET - 60_000),
                new SeriesStatsSource.SeriesZ("payment", "db.client.duration", 5.0, STANDARD, ONSET - 50_000),
                new SeriesStatsSource.SeriesZ("checkout", "process.cpu.utilization", 0.3, STANDARD, ONSET));
        ErrorSpanSource spans = (tenant, services, from, to) ->
                List.of(new ErrorSpanSource.ErrorSpanGroup("payment", "db.query", 12, ONSET - 30_000));

        return new DefaultCorrelationEngine(
                changes, series, spans, graph, ScoringWeights.DEFAULT, 15 * 60_000, 30 * 60_000, 2 * 60_000);
    }

    @Test
    void goldenIncidentProducesThePinnedRca() {
        RcaResult rca = new HeuristicRanker().rank(engine().correlate(SYMPTOM));

        // the conclusion: payment-side pool exhaustion story, high confidence, not a coin flip
        assertThat(rca.topHypothesis()).isEqualTo("db.pool.pending on payment z=+7.0");
        assertThat(rca.confidenceLabel()).isEqualTo("High");
        assertThat(rca.competingHypotheses()).isFalse();
        assertThat(rca.confidence()).isBetween(0.70, 0.95);

        // every hypothesis points at the payment side, none at the victim
        assertThat(rca.candidates()).hasSize(4);
        assertThat(rca.candidates())
                .allMatch(c -> c.scored().candidate().service().equals("payment"));

        // the full ranked story, pinned
        List<String> order = rca.candidates().stream()
                .map(c -> c.scored().candidate().description())
                .toList();
        assertThat(order)
                .containsExactly(
                        "db.pool.pending on payment z=+7.0",
                        "12 error spans in payment 'db.query'",
                        "db.client.duration on payment z=+5.0",
                        "deploy v2.3.1 on payment");

        // receipts: every candidate carries evidence, negative evidence rules out saturation
        assertThat(rca.candidates()).allMatch(c -> !c.scored().evidence().isEmpty());
        assertThat(rca.negativeEvidence()).singleElement().satisfies(negative -> {
            assertThat(negative.type()).isEqualTo(Evidence.Type.NEGATIVE);
            assertThat(negative.description()).contains("process.cpu.utilization normal");
        });

        // change-awareness: the deploy is present as a first-class ranked candidate
        assertThat(order).anyMatch(d -> d.contains("deploy v2.3.1"));
        assertThat(rca.engineVersion()).isEqualTo("rca-1.1.0");
    }

    @Test
    void ambiguousWorldIsReportedAsCompetingNotCertain() {
        // two unrelated services, same anomaly shape, no topology to separate them
        DependencyGraph emptyGraph = new InMemoryDependencyGraph();
        SeriesStatsSource series = (tenant, services, onset, lookback) -> List.of(
                new SeriesStatsSource.SeriesZ("svc-a", "latency", 5.0, STANDARD, ONSET - 60_000),
                new SeriesStatsSource.SeriesZ("svc-b", "latency", 5.1, STANDARD, ONSET - 60_000));
        DefaultCorrelationEngine engine = new DefaultCorrelationEngine(
                (t, s, f, to) -> List.of(),
                series,
                (t, s, f, to) -> List.of(),
                emptyGraph,
                ScoringWeights.DEFAULT,
                15 * 60_000,
                30 * 60_000,
                2 * 60_000);

        RcaResult rca = new HeuristicRanker().rank(engine.correlate(SYMPTOM));

        assertThat(rca.competingHypotheses()).isTrue();
        assertThat(rca.confidenceLabel()).isEqualTo("Competing");
        assertThat(rca.candidates().get(1).normalizedScore()).isGreaterThan(0.85);
    }

    @Test
    void candidateTypesSurviveTheFullPipeline() {
        RcaResult rca = new HeuristicRanker().rank(engine().correlate(SYMPTOM));
        assertThat(rca.candidates().stream()
                        .map(c -> c.scored().candidate().type())
                        .distinct())
                .containsExactlyInAnyOrder(Candidate.Type.METRIC, Candidate.Type.CHANGE, Candidate.Type.TRACE);
    }
}
