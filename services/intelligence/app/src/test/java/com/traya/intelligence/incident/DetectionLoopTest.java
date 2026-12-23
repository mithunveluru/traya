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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
    private record Series(String metric, long intervalMillis, LongToDoubleFunction valueAt) {}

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
                        windows.add(
                                "t1",
                                "checkout",
                                s.metric(),
                                T0 + t,
                                s.valueAt().applyAsDouble(t));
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
}
