package com.traya.intelligence.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.traya.intelligence.correlation.ClickHouseSpanSeriesSource;
import com.traya.intelligence.correlation.InMemoryDetectorWindows;
import com.traya.intelligence.correlation.SeriesStatsSource;
import com.traya.intelligence.detection.RuleSet;
import com.traya.telemetry.MetricMeaning;
import com.traya.telemetry.MetricMeaning.Temporality;
import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongFunction;
import java.util.function.LongToDoubleFunction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

/** Replays hand-written series through the shipped rules, the window statistics and the loop. */
class DetectionLoopTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final long TICK = 15_000;
    private static final long MINUTE = 60_000;
    private static final long FAULT = 40 * MINUTE;

    /** {@code valueAt} takes milliseconds since the start of the replay. */
    private record Series(long intervalMillis, LongFunction<Signal> pointAt) {
        Series(String metric, long intervalMillis, LongToDoubleFunction valueAt) {
            this(intervalMillis, t -> signal(metric, t, valueAt.applyAsDouble(t))
                    .build());
        }
    }

    private static Signal.Builder signal(String metric, long t, double value) {
        return Signal.builder()
                .tenantId("t1")
                .serviceName("checkout")
                .type(SignalType.METRIC)
                .name(metric)
                .timestampUnixNano((T0 + t) * 1_000_000)
                .value(value);
    }

    /** {@code started} is when the process began to count, in milliseconds since the start of the replay. */
    private static Series counter(String metric, long intervalMillis, long started, LongToDoubleFunction valueAt) {
        var meaning = new MetricMeaning(Temporality.CUMULATIVE, true, (T0 + started) * 1_000_000, null);
        return new Series(
                intervalMillis,
                t -> t <= started
                        ? null
                        : signal(metric, t, valueAt.applyAsDouble(t))
                                .metricMeaning(meaning)
                                .build());
    }

    /** One route of a delta histogram with bounds 0.1, 0.5 and 2 seconds; {@code countsAt} gives its buckets. */
    private static Series latency(String route, long intervalMillis, LongFunction<List<Long>> countsAt) {
        return new Series(intervalMillis, t -> {
            List<Long> counts = countsAt.apply(t);
            var histogram = new MetricMeaning.Histogram(1.0, List.of(0.1, 0.5, 2.0), counts);
            return signal(
                            "http.server.duration.count",
                            t,
                            counts.stream().mapToLong(Long::longValue).sum())
                    .attributes(Map.of("http.route", route))
                    .metricMeaning(new MetricMeaning(
                            Temporality.DELTA, true, (T0 + t - intervalMillis) * 1_000_000, histogram))
                    .build();
        });
    }

    private final InMemoryDetectorWindows windows = new InMemoryDetectorWindows();
    private final IncidentService incidents = mock(IncidentService.class);
    private final List<Series> series = new ArrayList<>();
    private final List<String> breaches = new ArrayList<>();
    private final List<String> recoveries = new ArrayList<>();
    private boolean postgresDown;
    private int lostRecoveries;
    private double peakZ;
    private long now;
    private DetectionLoop loop;

    @BeforeEach
    void wire() throws Exception {
        doAnswer(call -> breaches.add(String.format(
                        Locale.ROOT,
                        "%s at %ds z=%.2f (%s)",
                        call.getArgument(2),
                        now / 1000,
                        call.<Double>getArgument(3),
                        call.getArgument(5))))
                .when(incidents)
                .handleBreach(any(), any(), any(), anyDouble(), anyLong(), any());
        doAnswer(call -> {
                    if (postgresDown) {
                        lostRecoveries++;
                        throw new DataAccessResourceFailureException("postgres down");
                    }
                    return recoveries.add(call.getArgument(2) + " at " + now / 1000 + "s");
                })
                .when(incidents)
                .handleRecovery(any(), any(), any());

        SeriesStatsSource stats = windows.stats();
        SeriesStatsSource observed = (tenant, services, onset, lookback) -> {
            var result = stats.seriesStats(tenant, services, onset, lookback);
            result.forEach(s -> peakZ = Math.max(peakZ, Math.abs(s.z())));
            return result;
        };
        Clock clock = mock(Clock.class);
        when(clock.millis()).thenAnswer(call -> T0 + now);
        String rules;
        try (var yaml = getClass().getResourceAsStream("/detection-rules.yml")) {
            rules = new String(yaml.readAllBytes(), StandardCharsets.UTF_8);
        }
        loop = new DetectionLoop(
                new WindowCatalog(windows.redis()),
                observed,
                mock(ClickHouseSpanSeriesSource.class),
                RuleSet.parse(rules),
                incidents,
                clock,
                new SimpleMeterRegistry());
    }

    private void runUntil(long end) {
        while (now < end) {
            long previous = now;
            now += TICK;
            for (Series s : series) {
                for (long t = previous + 1000; t <= now; t += 1000) {
                    if (t % s.intervalMillis() == 0) {
                        Signal point = s.pointAt().apply(t);
                        if (point != null) {
                            windows.add(point);
                        }
                    }
                }
            }
            try {
                loop.tick();
            } catch (RuntimeException e) {
                // the scheduler logs it and ticks again
            }
        }
    }

    private static double noisy(double level, long t) {
        return level * (1 + 0.02 * (t / 15_000 % 5 - 2));
    }

    @Test
    void oneErrorOnANormallyZeroSeriesIsNotAnIncident() {
        series.add(new Series("http.server.errors", MINUTE, t -> t == FAULT ? 1 : 0));

        runUntil(FAULT + 10 * MINUTE);

        assertThat(breaches).isEmpty();
    }

    @Test
    void latencyAndErrorsFallingIsNotAnIncident() {
        series.add(new Series("http.server.duration.p99", 15_000, t -> noisy(t < FAULT ? 400 : 200, t)));
        series.add(new Series("http.server.errors", 15_000, t -> noisy(t < FAULT ? 50 : 5, t)));

        runUntil(FAULT + 10 * MINUTE);

        assertThat(breaches).isEmpty();
    }

    @Test
    void aSeriesReportedEveryTwoMinutesIsStillWatched() {
        series.add(new Series("every.minute.duration", MINUTE, t -> noisy(t < FAULT ? 100 : 10_000, t)));
        series.add(new Series("every.two.minutes.duration", 2 * MINUTE, t -> noisy(t < FAULT ? 100 : 10_000, t)));

        runUntil(FAULT + 10 * MINUTE);

        assertThat(breaches)
                .anyMatch(b -> b.startsWith("every.minute"))
                .anyMatch(b -> b.startsWith("every.two.minutes"));
    }

    @Test
    void aRecoveryThatCouldNotBeStoredIsRetried() {
        long fixed = FAULT + 5 * MINUTE;
        series.add(new Series("http.server.duration.p99", 15_000, t -> noisy(t < FAULT || t >= fixed ? 100 : 900, t)));
        runUntil(fixed);
        assertThat(breaches).hasSize(1);

        postgresDown = true;
        runUntil(fixed + 3 * MINUTE);
        postgresDown = false;
        assertThat(lostRecoveries).as("recoveries attempted during the outage").isPositive();
        runUntil(fixed + 10 * MINUTE);

        assertThat(recoveries).as("recoveries stored after postgres came back").isNotEmpty();
    }

    @Test
    void oneSeriesThatCannotBeStoredDoesNotHoldBackTheOthers() {
        doThrow(new DataAccessResourceFailureException("rejected"))
                .when(incidents)
                .handleBreach(any(), any(), eq("a.duration"), anyDouble(), anyLong(), any());
        series.add(new Series("a.duration", 15_000, t -> noisy(t < FAULT ? 100 : 900, t)));
        series.add(new Series("b.duration", 15_000, t -> noisy(t < FAULT + 3 * MINUTE ? 100 : 900, t)));

        runUntil(FAULT + 10 * MINUTE);

        assertThat(breaches).hasSize(1).allMatch(b -> b.startsWith("b.duration"));
    }

    @Test
    void aTripledRateOnACumulativeCounterIsABreach() {
        // an old counter, so its start-up ramp is not what fires
        series.add(counter(
                "orders.placed",
                15_000,
                -100_000_000,
                t -> 1_000_000 + 10 * (t / 1000.0) + 20 * Math.max(0, t - FAULT) / 1000.0));
        runUntil(FAULT);
        assertThat(breaches).as("healthy period").isEmpty();
        peakZ = 0;

        runUntil(FAULT + 10 * MINUTE);

        assertThat(breaches).as("breaches, peak |z| %.2f against 4", peakZ).isNotEmpty();
    }

    @Test
    void aDropInHttpRequestsIsABreach() {
        series.add(counter(
                "http.server.duration.count",
                15_000,
                -100_000_000,
                t -> 1_000_000 + 10 * (t / 1000.0) - 9 * Math.max(0, t - FAULT) / 1000.0));
        runUntil(FAULT);
        assertThat(breaches).as("healthy period").isEmpty();

        runUntil(FAULT + 10 * MINUTE);

        assertThat(breaches).isNotEmpty();
    }

    @Test
    void aSteadyRequestRateOnAFreshCumulativeCounterIsNotABreach() {
        series.add(counter("http.server.duration.count", 10_000, 0, t -> 10 * (t / 1000.0)));

        runUntil(30 * MINUTE);

        assertThat(breaches).as("peak |z| %.2f against 4", peakZ).isEmpty();
    }

    @Test
    void aRestartedCounterIsNotABreach() {
        long restart = FAULT + 7_000;
        series.add(until(restart, counter("orders.placed", 15_000, -100_000_000, t -> 1_000_000 + t / 100.0)));
        series.add(counter("orders.placed", 15_000, restart, t -> (t - restart) / 100.0));

        runUntil(FAULT + 10 * MINUTE);

        assertThat(breaches).as("peak |z| %.2f", peakZ).isEmpty();
    }

    @Test
    void replicasCountingOnTheirOwnAreNotABreach() {
        series.add(counter("orders.placed", 15_000, -100_000_000, t -> 1_000_000 + t / 100.0));
        series.add(counter("orders.placed", 5_000, -3_000, t -> (t + 3_000) / 100.0));

        runUntil(FAULT);

        assertThat(breaches).as("peak |z| %.2f", peakZ).isEmpty();
    }

    @Test
    void aNoisyStartDoesNotHideAFaultTenMinutesLater() {
        series.add(new Series("worker.load", 15_000, t -> {
            boolean starting = t > FAULT - 15 * MINUTE && t < FAULT - 11 * MINUTE;
            return t < FAULT ? starting && t % MINUTE == 0 ? 40 : noisy(10, t) : 20;
        }));
        runUntil(FAULT);
        assertThat(breaches).as("healthy period").isEmpty();

        runUntil(FAULT + 5 * MINUTE);

        assertThat(breaches).as("peak |z| %.2f against 6", peakZ).isNotEmpty();
    }

    private static Series until(long end, Series s) {
        return new Series(s.intervalMillis(), t -> t < end ? s.pointAt().apply(t) : null);
    }

    @Test
    void aSlowTailIsALatencyBreach() {
        series.add(latency("/pay", 15_000, t -> t < FAULT ? List.of(97L, 3L, 0L, 0L) : List.of(90L, 0L, 10L, 0L)));

        runUntil(FAULT + 5 * MINUTE);

        assertThat(breaches)
                .hasSize(1)
                .allMatch(b -> b.startsWith("http.server.duration.p95 at") && b.contains("http.route=/pay"));
    }

    @Test
    void moreTrafficAloneIsNotABreach() {
        series.add(latency("/pay", 15_000, t -> t < FAULT ? List.of(97L, 3L, 0L, 0L) : List.of(291L, 9L, 0L, 0L)));

        runUntil(FAULT + 5 * MINUTE);

        assertThat(breaches).isEmpty();
    }

    @Test
    void oneSlowRouteIsFoundAmongHealthyOnes() {
        for (String route : List.of("/a", "/b", "/c", "/d")) {
            series.add(latency(route, 15_000, t -> List.of(97L, 3L, 0L, 0L)));
        }
        series.add(latency("/pay", 15_000, t -> t < FAULT ? List.of(97L, 3L, 0L, 0L) : List.of(0L, 0L, 100L, 0L)));

        runUntil(FAULT + 5 * MINUTE);

        assertThat(breaches).hasSize(1).allMatch(b -> b.contains("http.route=/pay"));
    }

    @Test
    void routesOfOneMetricBreachOnceAndRecoverWithTheLast() {
        long firstFixed = FAULT + 5 * MINUTE;
        long lastFixed = FAULT + 10 * MINUTE;
        series.add(latency("/a", 15_000, t -> slowBetween(t, FAULT, firstFixed)));
        series.add(latency("/b", 15_000, t -> slowBetween(t, FAULT + MINUTE, lastFixed)));

        runUntil(lastFixed);
        assertThat(breaches).hasSize(1);
        assertThat(recoveries).isEmpty();

        runUntil(lastFixed + 5 * MINUTE);
        assertThat(breaches).hasSize(1);
        assertThat(recoveries).hasSize(1);
    }

    private static List<Long> slowBetween(long t, long from, long to) {
        return t < from || t >= to ? List.of(97L, 3L, 0L, 0L) : List.of(0L, 0L, 100L, 0L);
    }
}
