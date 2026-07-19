package com.traya.intelligence.incident;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** Which tenants and services currently have detector windows in Redis. */
@Component
class WindowCatalog {

    private final StringRedisTemplate redis;

    WindowCatalog(StringRedisTemplate redis) {
        this.redis = redis;
    }

    Map<String, Set<String>> tenantServices() {
        Map<String, Set<String>> catalog = new HashMap<>();
        try (Cursor<String> cursor =
                redis.scan(ScanOptions.scanOptions().match("win:*").count(500).build())) {
            while (cursor.hasNext()) {
                String[] parts = cursor.next().split(":", 4);
                if (parts.length == 4) {
                    catalog.computeIfAbsent(parts[1], t -> new HashSet<>()).add(parts[2]);
                }
            }
        }
        return catalog;
    }
}
