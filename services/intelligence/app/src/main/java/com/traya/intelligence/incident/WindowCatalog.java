package com.traya.intelligence.incident;

import com.traya.telemetry.DetectorWindows;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** Which tenants and services have reported metrics lately. */
@Component
class WindowCatalog {

    private final StringRedisTemplate redis;

    WindowCatalog(StringRedisTemplate redis) {
        this.redis = redis;
    }

    Map<String, Set<String>> tenantServices(long sinceMillis) {
        Map<String, Set<String>> catalog = new HashMap<>();
        Set<String> members =
                redis.opsForZSet().rangeByScore(DetectorWindows.SERVICES_KEY, sinceMillis, Double.POSITIVE_INFINITY);
        for (String member : members) {
            String[] parts = member.split(":", 2);
            catalog.computeIfAbsent(parts[0], t -> new HashSet<>()).add(parts[1]);
        }
        return catalog;
    }
}
