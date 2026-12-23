package com.traya.intelligence.correlation;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.intelligence.correlation.SeriesStatsSource.SeriesZ;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RedisSeriesStatsSourceTest {

    private static final long ONSET = 1_700_000_000_000L;
    private static final long LOOKBACK = 15 * 60_000;

    private final InMemoryDetectorWindows windows = new InMemoryDetectorWindows();
    private final SeriesStatsSource stats = windows.stats();

    private List<SeriesZ> read() {
        return stats.seriesStats("t1", Set.of("checkout"), ONSET, LOOKBACK);
    }

    private void seed(long from, long to, long step, double value) {
        for (long t = from; t < to; t += step) {
            windows.add("t1", "checkout", "m", ONSET + t, value);
        }
    }

    @Test
    void aSecondReadFetchesOnlyWhatChanged() {
        seed(-LOOKBACK, 80_000, 1000, 50);
        List<SeriesZ> first = read();
        int all = windows.chunksRead();
        assertThat(all).isGreaterThan(5);

        assertThat(read()).isEqualTo(first);
        assertThat(windows.chunksRead()).isEqualTo(all);
    }

    @Test
    void samplesThatArriveLateAreSeen() {
        seed(0, 80_000, 1000, 50);
        assertThat(read()).isEmpty();

        // the stream-processor catches up on what it missed
        seed(-LOOKBACK, 0, 1000, 10);

        assertThat(read()).singleElement().satisfies(s -> {
            assertThat(s.baseline().median()).isEqualTo(10);
            assertThat(s.recentMedian()).isEqualTo(50);
        });
    }

    @Test
    void aSeriesThatStoppedReportingIsNotRead() {
        seed(-LOOKBACK, -1000, 1000, 50);

        assertThat(read()).isEmpty();
        assertThat(windows.chunksRead()).isZero();
    }

    @Test
    void aSparseSeriesReachesFurtherBackThanTheLookback() {
        seed(-2 * LOOKBACK + 60_000, 80_000, 120_000, 50);

        assertThat(read()).hasSize(1);
    }
}
