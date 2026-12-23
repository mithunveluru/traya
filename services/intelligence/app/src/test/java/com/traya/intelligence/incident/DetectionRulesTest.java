package com.traya.intelligence.incident;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.intelligence.detection.RuleSet;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Which shipped rule judges a metric. */
class DetectionRulesTest {

    @ParameterizedTest
    @CsvSource({
        "system.cpu.idle, cpu-left",
        "cpu_usage_idle, cpu-left",
        "system.memory.available, memory-left",
        "node_memory_MemAvailable_bytes, memory-left",
        "node_memory_MemFree_bytes, memory-left",
        "system.memory.free, memory-left",
        "system.disk.free, disk-left",
        "disk_free_bytes, disk-left",
        "hikaricp.connections.pool.idle, pool-left",
        "db_pool_idle_connections, pool-left",
        "db.pool.available, pool-left",
        // the words inside other words, or where they do not mean something is left
        "jvm.gc.memory.freed, memory",
        "memory.freeze.count, memory",
        "disk.freeze_time, disk",
        "db.pool.unavailable, saturation",
        "db.pool.idle_timeouts, saturation",
        "db.pool.pending, saturation",
        "disk.free.errors, error-rate-spike",
        "system.memory.usage, memory",
        "process.cpu.utilization, cpu",
        "worker.idle, statistical-default",
        "http.server.duration.count, request-drop",
        "http.server.duration.p95, latency-spike"
    })
    void eachMetricIsJudgedByTheRuleMeantForIt(String metric, String rule) throws Exception {
        try (var yaml = getClass().getResourceAsStream("/detection-rules.yml")) {
            RuleSet rules = RuleSet.parse(new String(yaml.readAllBytes(), StandardCharsets.UTF_8));

            assertThat(rules.match(metric).orElseThrow().name()).isEqualTo(rule);
        }
    }
}
