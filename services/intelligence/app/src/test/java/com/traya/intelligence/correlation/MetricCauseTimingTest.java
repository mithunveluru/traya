package com.traya.intelligence.correlation;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.intelligence.dependency.EdgeObservation;
import com.traya.intelligence.dependency.InMemoryDependencyGraph;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** db moves a minute before the symptom, cache a minute after it, both by the same amount. */
class MetricCauseTimingTest {

    private static final long ONSET = 1_700_000_000_000L;
    private static final long DB_MOVED = ONSET - 60_000;
    private static final long CACHE_MOVED = ONSET + 60_000;
    private static final long INTERVAL = 10_000;
    private static final long LOOKBACK = 15 * 60_000;

    private static SeriesStatsSource recorded() {
        InMemoryDetectorWindows windows = new InMemoryDetectorWindows();
        for (long ts = ONSET - 20 * 60_000; ts <= ONSET + 5 * 60_000; ts += INTERVAL) {
            double calm = ts / INTERVAL % 2 == 0 ? 99 : 101;
            windows.add("t1", "db", "query.latency", ts, ts >= DB_MOVED ? 200 : calm);
            windows.add("t1", "cache", "query.latency", ts, ts >= CACHE_MOVED ? 200 : calm);
        }
        return windows.stats();
    }

    @Test
    void eachSeriesIsTimedAtItsOwnChange() {
        Map<String, Long> firstAnomalous = recorded()
                .changes("t1", Set.of("db", "cache"), ONSET - DefaultCorrelationEngine.PRE_ONSET_SLACK_MILLIS, LOOKBACK)
                .stream()
                .collect(Collectors.toMap(s -> s.service(), s -> (s.firstAnomalousMillis() - ONSET) / 1000));

        assertThat(firstAnomalous.get("db")).as("db, seconds from onset").isBetween(-80L, -40L);
        assertThat(firstAnomalous.get("cache")).as("cache, seconds from onset").isBetween(40L, 80L);
    }

    @Test
    void aSeriesThatMovedBeforeTheSymptomOutranksOneThatMovedAfter() {
        InMemoryDependencyGraph graph = new InMemoryDependencyGraph();
        graph.observe(new EdgeObservation("t1", "checkout", "db", ONSET, 5, false));
        graph.observe(new EdgeObservation("t1", "checkout", "cache", ONSET, 5, false));

        Map<String, Double> scores = new DefaultCorrelationEngine(
                        (t, s, f, to) -> List.of(),
                        recorded(),
                        (t, s, f, to) -> List.of(),
                        graph,
                        ScoringWeights.DEFAULT,
                        LOOKBACK,
                        2 * LOOKBACK,
                        2 * 60_000)
                .correlate(new Symptom("t1", "checkout", "latency", ONSET)).candidates().stream()
                        .collect(Collectors.toMap(c -> c.candidate().service(), ScoredCandidate::score));

        assertThat(scores.get("db")).as("scores %s", scores).isGreaterThan(scores.get("cache"));
    }
}
