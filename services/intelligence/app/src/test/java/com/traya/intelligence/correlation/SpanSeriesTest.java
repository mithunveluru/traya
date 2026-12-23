package com.traya.intelligence.correlation;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.intelligence.correlation.SeriesStatsSource.SeriesZ;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;

class SpanSeriesTest {

    private static final long BUCKET = 15_000;
    private static final long NOW = 1_700_000_010_000L / BUCKET * BUCKET + 5_000;
    private static final long OPEN_BUCKET_END = NOW - 5_000 + BUCKET;
    private static final long ONSET = NOW - 90_000;
    private static final long LOOKBACK = 15 * 60_000;
    private static final double FIRES = 4;

    private final List<SpanBucket> buckets = new ArrayList<>();

    private record Calls(long requests, long errors, long rateLimited, double p95Millis) {}

    /** {@code callsAt} takes the bucket's age: 0 is the one still open, null leaves it out. */
    private void traffic(String service, String dependency, IntFunction<Calls> callsAt) {
        for (int age = 80; age >= 0; age--) {
            Calls calls = callsAt.apply(age);
            if (calls != null) {
                buckets.add(new SpanBucket(
                        service,
                        dependency,
                        OPEN_BUCKET_END - age * BUCKET,
                        calls.requests(),
                        calls.errors(),
                        calls.rateLimited(),
                        calls.p95Millis()));
            }
        }
    }

    private static boolean recent(int age) {
        return age <= 6;
    }

    private List<SeriesZ> stats() {
        return SpanSeries.stats(buckets, ONSET, LOOKBACK, NOW);
    }

    private SeriesZ stat(String metric) {
        return stats().stream()
                .filter(s -> s.metricName().equals(metric))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void steadyTrafficIsNormalOnEverySeries() {
        traffic("checkout", "", age -> new Calls(100 + age % 5, age % 3, 0, 40 + age % 4));
        traffic("checkout", "redis", age -> new Calls(200 + age % 7, 0, 0, 2));

        assertThat(stats())
                .extracting(SeriesZ::metricName)
                .containsExactlyInAnyOrder(
                        "request.rate",
                        "request.error_ratio",
                        "request.rate_limited_ratio",
                        "request.duration.p95",
                        "dependency.redis.rate",
                        "dependency.redis.error_ratio",
                        "dependency.redis.duration.p95");
        assertThat(stats()).allMatch(s -> s.service().equals("checkout") && Math.abs(s.z()) < 2);
    }

    @Test
    void aFailingDependencyStandsOut() {
        traffic("checkout", "redis", age -> recent(age) ? new Calls(90, 88, 0, 2_000) : new Calls(200, 0, 0, 2));

        assertThat(stat("dependency.redis.error_ratio").z()).isGreaterThan(FIRES);
        assertThat(stat("dependency.redis.duration.p95").z()).isGreaterThan(FIRES);
        assertThat(stat("dependency.redis.error_ratio").recentMedian()).isEqualTo(88 / 90.0);
    }

    @Test
    void aFloodOfRejectionsStandsOutWithoutErrors() {
        traffic("checkout", "", age -> recent(age) ? new Calls(100, 0, 98, 1) : new Calls(100, 0, 2, 40));

        assertThat(stat("request.rate_limited_ratio").z()).isGreaterThan(FIRES);
        assertThat(stat("request.error_ratio").z()).isZero();
    }

    @Test
    void oneFailurePerBucketOfFewRequestsIsNotEnough() {
        traffic("checkout", "", age -> new Calls(8, recent(age) ? 1 : 0, 0, 40));

        assertThat(stat("request.error_ratio").z()).isEqualTo(1);
    }

    @Test
    void mostOfAFewRequestsFailingIsEnough() {
        traffic("checkout", "", age -> new Calls(8, recent(age) ? 7 : 0, 0, 40));

        assertThat(stat("request.error_ratio").z()).isGreaterThan(FIRES);
    }

    @Test
    void aSmallRiseOnABusyServiceIsNotEnough() {
        traffic("busy", "", age -> new Calls(10_000, recent(age) ? 300 : 0, 0, 40));

        assertThat(stat("request.error_ratio").z()).isBetween(2.0, FIRES - 0.5);
    }

    @Test
    void bucketsWithTooFewRequestsGiveNoRatioOrLatency() {
        traffic("quiet", "", age -> new Calls(2, recent(age) ? 2 : 0, 0, 40));

        assertThat(stats()).extracting(SeriesZ::metricName).containsExactly("request.rate");
    }

    @Test
    void latencyMovingByLessThanAFewMillisecondsIsNotEnough() {
        traffic("checkout", "redis", age -> new Calls(200, 0, 0, recent(age) ? 0.9 : 0.2));

        assertThat(stat("dependency.redis.duration.p95").z()).isLessThan(1);
    }

    @Test
    void bucketsThatMayStillFillUpAreIgnored() {
        // age 1 ended 5 s ago, inside the time spans need to arrive
        traffic("checkout", "", age -> age <= 1 ? new Calls(5, 5, 0, 900) : new Calls(100, 0, 0, 40));

        assertThat(stats()).isNotEmpty().allMatch(s -> s.z() == 0);
    }

    @Test
    void aServiceThatStopsBeingCalledDropsToZero() {
        traffic("stopped", "", age -> recent(age) ? null : new Calls(150, 0, 0, 40));
        traffic("other", "", age -> new Calls(150, 0, 0, 40));

        SeriesZ rate = stats().stream()
                .filter(s -> s.service().equals("stopped") && s.metricName().equals("request.rate"))
                .findFirst()
                .orElseThrow();
        assertThat(rate.recentMedian()).isZero();
        assertThat(rate.baseline().median()).isEqualTo(10);
        assertThat(rate.z()).isLessThan(-6);
    }

    @Test
    void whenNoServiceReportsItIsALagNotADrop() {
        traffic("checkout", "", age -> age <= 4 ? null : new Calls(150, 0, 0, 40));
        traffic("payment", "", age -> age <= 4 ? null : new Calls(150, 0, 0, 40));

        assertThat(stats()).isNotEmpty().allMatch(s -> s.z() == 0);
    }

    @Test
    void sparseTrafficDoesNotLookLikeARateChange() {
        // two or three requests in a bucket where one is usual is what chance gives
        traffic("quiet", "", age -> new Calls(recent(age) ? 3 : 1, 0, 0, 40));

        assertThat(stat("request.rate").z()).isLessThan(3);
    }

    @Test
    void spansDatedInTheFutureAreIgnored() {
        traffic("checkout", "", age -> new Calls(100, 0, 0, 40));
        buckets.add(new SpanBucket("checkout", "", OPEN_BUCKET_END + 60 * BUCKET, 100, 100, 0, 900));

        assertThat(stats()).isNotEmpty().allMatch(s -> s.z() == 0);
    }

    @Test
    void aSeriesWithoutHistoryIsNotJudged() {
        traffic("new", "", age -> recent(age) ? new Calls(100, 100, 0, 40) : null);

        assertThat(stats()).isEmpty();
    }
}
