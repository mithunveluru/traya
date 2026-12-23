package com.traya.intelligence.correlation;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.telemetry.DetectorWindows;
import com.traya.telemetry.MetricMeaning;
import com.traya.telemetry.MetricMeaning.Histogram;
import com.traya.telemetry.MetricMeaning.Temporality;
import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import com.traya.telemetry.WindowSample;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class DetectorWindowReaderTest {

    private static final long T0 = 1_700_000_040_000L;
    private static final long MINUTE = 60_000;

    private final InMemoryDetectorWindows windows = new InMemoryDetectorWindows();

    private static Signal latency(int route, long tsMillis) {
        var histogram = new Histogram(12.0, List.of(0.1, 0.5, 2.0), List.of(90L, 5L, 4L, 1L));
        return Signal.builder()
                .tenantId("t1")
                .serviceName("checkout")
                .type(SignalType.METRIC)
                .name("http.server.duration.count")
                .attributes(Map.of("http.route", "/" + route))
                .timestampUnixNano(tsMillis * 1_000_000)
                .value(100.0)
                .metricMeaning(new MetricMeaning(Temporality.DELTA, true, null, histogram))
                .build();
    }

    private void report(int routes, long fromMillis, long toMillis) {
        for (long t = fromMillis; t < toMillis; t += 10_000) {
            for (int route = 0; route < routes; route++) {
                windows.add(latency(route, t));
            }
        }
    }

    private static List<List<String>> lookback(int routes, long onsetMillis) {
        return IntStream.range(0, routes)
                .mapToObj(route -> DetectorWindows.chunkKeys(
                        "t1",
                        "checkout",
                        DetectorWindows.series(latency(route, onsetMillis)),
                        onsetMillis - 10 * MINUTE,
                        onsetMillis))
                .toList();
    }

    @Test
    void chunksNoReadCanReachAreDropped() {
        var reader = new DetectorWindowReader(windows.redis());
        long perSeries = DetectorWindows.RETENTION.toMillis() / DetectorWindows.CHUNK_MILLIS + 2;

        for (long now = T0; now < T0 + 180 * MINUTE; now += 2 * MINUTE) {
            report(3, now, now + 2 * MINUTE);
            reader.read(lookback(3, now), now);

            assertThat(reader.keptChunks())
                    .as("chunks kept after %d min", (now - T0) / MINUTE)
                    .isLessThanOrEqualTo((int) (3 * perSeries));
        }
    }

    @Test
    void whatIsKeptIsBoundedInBytes() {
        report(20, T0 - 10 * MINUTE, T0);
        List<List<WindowSample>> all = new DetectorWindowReader(windows.redis()).read(lookback(20, T0), T0);
        var small = new DetectorWindowReader(windows.redis(), 100_000);

        List<List<WindowSample>> read = small.read(lookback(20, T0), T0);

        assertThat(read).usingRecursiveComparison().isEqualTo(all);
        // a chunk is twelve points of 180 bytes and what every chunk costs
        assertThat(small.keptChunks()).isBetween(20, 45);
        assertThat(small.keptBytes()).isLessThanOrEqualTo(100_000);
    }
}
