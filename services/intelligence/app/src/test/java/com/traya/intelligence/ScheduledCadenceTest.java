package com.traya.intelligence;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.security.TokenMint;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.scheduling.config.IntervalTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.test.annotation.DirtiesContext;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
            "traya.auth.secret=" + TokenMint.TEST_SECRET,
            "TRAYA_CLOCK_REAL_START_MS=1700000000000",
            "TRAYA_CLOCK_SIM_START_MS=1000000000000",
            "TRAYA_CLOCK_SPEED=10"
        })
class ScheduledCadenceTest {

    @Autowired
    ScheduledTaskHolder scheduled;

    @Test
    void everyScheduledDelayIsDividedByTheSpeed() {
        Map<String, Duration> delays = scheduled.getScheduledTasks().stream()
                .collect(Collectors.toMap(
                        task -> task.toString().replaceFirst("^com\\.traya\\.intelligence\\.", ""),
                        task -> ((IntervalTask) task.getTask()).getIntervalDuration()));

        assertThat(delays)
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        "incident.DetectionLoop.tick", Duration.ofMillis(1_500),
                        "incident.IncidentService.sweepStaleFiringSeries", Duration.ofMillis(6_000),
                        "dependency.EdgeSnapshotter.snapshot", Duration.ofMillis(6_000)));
    }
}
