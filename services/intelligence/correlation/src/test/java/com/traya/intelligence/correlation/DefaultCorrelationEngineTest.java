package com.traya.intelligence.correlation;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.intelligence.dependency.DependencyGraph;
import com.traya.intelligence.dependency.EdgeObservation;
import com.traya.intelligence.dependency.InMemoryDependencyGraph;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The checkout/payment scenario from ARCHITECTURE §1.3 against fake sources. */
class DefaultCorrelationEngineTest {

    private static final long ONSET = 1_700_000_000_000L;
    // the recent value is its own z
    private static final RobustStats.Baseline STANDARD = new RobustStats.Baseline(0, 1);
    private static final long LOOKBACK = 15 * 60 * 1_000;
    private static final long EXTENDED = 30 * 60 * 1_000;
    private static final long SETTLE = 2 * 60 * 1_000;
    private static final Symptom SYMPTOM = new Symptom("t1", "checkout", "http.server.duration.p99", ONSET);

    // checkout calls payment, payment calls its db
    private static DependencyGraph graph() {
        InMemoryDependencyGraph graph = new InMemoryDependencyGraph();
        graph.observe(new EdgeObservation("t1", "checkout", "payment", ONSET, 5, false));
        graph.observe(new EdgeObservation("t1", "payment", "db:postgres", ONSET, 5, false));
        return graph;
    }

    private static final ChangeEventSource CHANGES = (tenant, services, from, to) -> {
        assertThat(services).contains("checkout", "payment");
        return List.of(new ChangeEventSource.ChangeEvent("payment", "deploy", "v2.3.1", ONSET - 2 * 60_000, "evt_1"));
    };

    private static final SeriesStatsSource SERIES = (tenant, services, onset, lookback) -> List.of(
            new SeriesStatsSource.SeriesZ("payment", "db.pool.pending", 7.0, STANDARD, ONSET - 60_000),
            new SeriesStatsSource.SeriesZ("checkout", "process.cpu.utilization", 0.3, STANDARD, ONSET - 60_000),
            new SeriesStatsSource.SeriesZ("checkout", "http.server.duration.p99", 6.0, STANDARD, ONSET));

    private static final ErrorSpanSource SPANS = (tenant, services, from, to) ->
            List.of(new ErrorSpanSource.ErrorSpanGroup("payment", "db.query", 12, ONSET - 30_000));

    private DefaultCorrelationEngine engine(
            ChangeEventSource changes, SeriesStatsSource series, ErrorSpanSource spans) {
        return new DefaultCorrelationEngine(
                changes, series, spans, graph(), ScoringWeights.DEFAULT, LOOKBACK, EXTENDED, SETTLE);
    }

    @Test
    void latencySpikeYieldsRankedEvidenceBackedCandidates() {
        CorrelationResult result = engine(CHANGES, SERIES, SPANS).correlate(SYMPTOM);

        assertThat(result.candidates()).hasSize(3);
        // every candidate is scored, ordered, and carries evidence
        assertThat(result.candidates()).isSortedAccordingTo((a, b) -> Double.compare(b.score(), a.score()));
        assertThat(result.candidates()).allSatisfy(c -> {
            assertThat(c.score()).isGreaterThan(0);
            assertThat(c.evidence()).isNotEmpty();
        });
        // the payment-side cause family dominates; the symptom's own series is excluded
        assertThat(result.candidates().get(0).candidate().service()).isEqualTo("payment");
        assertThat(result.candidates())
                .noneMatch(c -> c.candidate().description().contains("http.server.duration.p99 on checkout"));
    }

    @Test
    void aFailedCallNamesWhatWasCalledAndWhoCalledIt() {
        ErrorSpanSource calls = (tenant, services, from, to) ->
                List.of(new ErrorSpanSource.ErrorSpanGroup("payment", "checkout", "Charge", 12, ONSET - 30_000));

        CorrelationResult result = engine(CHANGES, SERIES, calls).correlate(SYMPTOM);

        assertThat(result.candidates()).anySatisfy(c -> {
            assertThat(c.candidate().service()).isEqualTo("payment");
            assertThat(c.candidate().description()).isEqualTo("12 failed 'Charge' calls on payment from checkout");
        });
    }

    @Test
    void cpuNormalAppearsAsNegativeEvidence() {
        CorrelationResult result = engine(CHANGES, SERIES, SPANS).correlate(SYMPTOM);
        assertThat(result.negativeEvidence()).hasSize(1);
        Evidence negative = result.negativeEvidence().get(0);
        assertThat(negative.type()).isEqualTo(Evidence.Type.NEGATIVE);
        assertThat(negative.description())
                .contains("process.cpu.utilization normal")
                .contains("checkout");
    }

    @Test
    void theAttributeSetsOfAMetricCountOnceAsTheWorstOfThem() {
        SeriesStatsSource routes = (tenant, services, onset, lookback) -> List.of(
                attributed("payment", "db.duration.p95", "table=a", 4.0),
                attributed("payment", "db.duration.p95", "table=b", 9.0),
                attributed("checkout", "http.server.duration.p99", "http.route=/pay", 8.0),
                attributed("checkout", "process.cpu.utilization", "pod=a", 0.3),
                attributed("checkout", "process.cpu.utilization", "pod=b", 2.0));

        CorrelationResult result = engine((t, s, f, to) -> List.of(), routes, (t, s, f, to) -> List.of())
                .correlate(SYMPTOM);

        assertThat(result.candidates())
                .singleElement()
                .satisfies(c -> assertThat(c.candidate().description()).isEqualTo("db.duration.p95 on payment z=+9.0"));
        // one busy pod is enough to not call the cpu normal
        assertThat(result.negativeEvidence()).isEmpty();
    }

    private static SeriesStatsSource.SeriesZ attributed(String service, String metric, String attributes, double z) {
        return new SeriesStatsSource.SeriesZ(service, metric, attributes, z, STANDARD, ONSET);
    }

    @Test
    void emptyWindowWidensAdaptively() {
        // the deploy sits 20 min back: invisible at 15 min lookback, found at 30
        ChangeEventSource oldChange = (tenant, services, from, to) -> ONSET - from > LOOKBACK
                ? List.of(new ChangeEventSource.ChangeEvent("payment", "deploy", "v1.9", ONSET - 20 * 60_000, "evt_9"))
                : List.of();
        SeriesStatsSource quiet = (tenant, services, onset, lookback) -> List.of();
        ErrorSpanSource none = (tenant, services, from, to) -> List.of();

        CorrelationResult result = engine(oldChange, quiet, none).correlate(SYMPTOM);

        assertThat(result.lookbackMillis()).isEqualTo(EXTENDED);
        assertThat(result.candidates()).hasSize(1);
        assertThat(result.candidates().get(0).candidate().description()).contains("v1.9");
    }

    @Test
    void aFailingSourceIsNamedInDegradedSourcesButDoesNotFailAnalysis() {
        ErrorSpanSource down = (tenant, services, from, to) -> {
            throw new RuntimeException("clickhouse unavailable");
        };
        CorrelationResult result = engine(CHANGES, SERIES, down).correlate(SYMPTOM);

        // analysis still succeeds on the surviving sources
        assertThat(result.candidates()).isNotEmpty();
        // but records honestly that the trace store was not seen
        assertThat(result.degradedSources()).containsExactly("trace store");
    }

    @Test
    void completeAnalysisReportsNoDegradedSources() {
        assertThat(engine(CHANGES, SERIES, SPANS).correlate(SYMPTOM).degradedSources())
                .isEmpty();
    }

    @Test
    void infraEventsBecomeInfraCandidates() {
        ChangeEventSource infra = (tenant, services, from, to) ->
                List.of(new ChangeEventSource.ChangeEvent("payment", "infra", null, ONSET - 60_000, "evt_2"));
        SeriesStatsSource quiet = (tenant, services, onset, lookback) -> List.of();
        CorrelationResult result =
                engine(infra, quiet, (t, s, f, to2) -> List.of()).correlate(SYMPTOM);
        assertThat(result.candidates().get(0).candidate().type()).isEqualTo(Candidate.Type.INFRA);
    }

    @Test
    void closureCoversTwoHopsIncludingResources() {
        Set<String>[] seen = new Set[1];
        ChangeEventSource capture = (tenant, services, from, to) -> {
            seen[0] = services;
            return List.of();
        };
        engine(capture, (t, s, o, l) -> List.of(), (t, s, f, to2) -> List.of()).correlate(SYMPTOM);
        assertThat(seen[0]).containsExactlyInAnyOrder("checkout", "payment", "db:postgres");
    }
}
