package com.traya.telemetry;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

/**
 * Layout of the detector windows in Redis, shared by the stream-processor, which writes them, and intelligence.
 *
 * <ul>
 *   <li>{@code win:{tenant}:{service}:{series}:{chunk}}: hash of sample nanoseconds to {@link WindowSample}, so a
 *       redelivered sample overwrites itself. A chunk covers two minutes and expires whole. Up to 128 short entries
 *       Redis packs a hash tightly, which a chunk of a series sampled every second stays under
 *   <li>{@code wins:{tenant}:{service}}: sorted set of series by the time of their newest sample
 *   <li>{@code wins}: sorted set of {@code {tenant}:{service}} by the time of their newest sample
 * </ul>
 */
public final class DetectorWindows {

    /**
     * Detection reaches back 30 minutes and 90 seconds. The rest lets an incident that is analysed again half an hour
     * after its onset still see what was normal before it.
     */
    public static final Duration RETENTION = Duration.ofMinutes(45);

    public static final long CHUNK_MILLIS = 120_000;
    public static final String SERVICES_KEY = "wins";

    private static final int MAX_LABEL_LENGTH = 200;

    private DetectorWindows() {}

    public static String serviceMember(String tenantId, String service) {
        return tenantId + ":" + service;
    }

    public static String seriesKey(String tenantId, String service) {
        return SERVICES_KEY + ":" + serviceMember(tenantId, service);
    }

    public static long chunk(long tsMillis) {
        return Math.floorDiv(tsMillis, CHUNK_MILLIS);
    }

    public static String chunkKey(String tenantId, String service, String series, long chunk) {
        return "win:" + serviceMember(tenantId, service) + ":" + series + ":" + chunk;
    }

    /** The metric name, followed by the attribute set in braces if there is one. */
    public static String series(Signal s) {
        if (s.attributes().isEmpty()) {
            return s.name();
        }
        String label = s.attributes().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining(","));
        if (label.length() > MAX_LABEL_LENGTH) {
            UUID rest = UUID.nameUUIDFromBytes(label.getBytes(StandardCharsets.UTF_8));
            label = label.substring(0, MAX_LABEL_LENGTH) + "~" + rest;
        }
        return s.name() + "{" + label + "}";
    }

    public static String metric(String series) {
        int brace = series.indexOf('{');
        return brace < 0 ? series : series.substring(0, brace);
    }

    /** The attribute set of a series without its braces, empty if it has none. */
    public static String attributes(String series) {
        int brace = series.indexOf('{');
        return brace < 0 ? "" : series.substring(brace + 1, series.length() - 1);
    }

    /** False for the {@code .sum} of a histogram, which its {@code .count} already carries. */
    public static boolean isWatched(Signal s) {
        return s.type() == SignalType.METRIC
                && (s.metricMeaning() == null
                        || s.metricMeaning().histogram() == null
                        || s.name().endsWith(".count"));
    }

    /** The keys that hold the samples of a series between two moments, in time order. */
    public static List<String> chunkKeys(
            String tenantId, String service, String series, long fromMillis, long toMillis) {
        return LongStream.rangeClosed(chunk(fromMillis), chunk(toMillis))
                .mapToObj(chunk -> chunkKey(tenantId, service, series, chunk))
                .toList();
    }
}
