package com.traya.intelligence.correlation;

import com.traya.telemetry.DetectorWindows;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Seeds a real Redis with level samples the way the stream-processor stores them. */
public final class RedisWindows {

    private RedisWindows() {}

    public static void add(
            StringRedisTemplate redis, String tenantId, String service, String metric, long tsMillis, double value) {
        redis.opsForHash()
                .put(
                        DetectorWindows.chunkKey(tenantId, service, metric, DetectorWindows.chunk(tsMillis)),
                        Long.toString(tsMillis * 1_000_000),
                        Double.toString(value));
        index(redis, DetectorWindows.seriesKey(tenantId, service), metric, tsMillis);
        index(redis, DetectorWindows.SERVICES_KEY, DetectorWindows.serviceMember(tenantId, service), tsMillis);
    }

    private static void index(StringRedisTemplate redis, String key, String member, long tsMillis) {
        Double newest = redis.opsForZSet().score(key, member);
        if (newest == null || newest < tsMillis) {
            redis.opsForZSet().add(key, member, tsMillis);
        }
    }
}
