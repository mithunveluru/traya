package com.traya.intelligence;

import java.time.Clock;
import java.util.Objects;
import java.util.stream.Stream;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(ClockWiring.ClockProperties.class)
class ClockWiring {

    @ConfigurationProperties(prefix = "traya.clock")
    record ClockProperties(Long realStartMs, Long simStartMs, Double speed) {

        ClockProperties {
            long set = Stream.of(realStartMs, simStartMs, speed)
                    .filter(Objects::nonNull)
                    .count();
            if (set != 0 && set != 3) {
                throw new IllegalArgumentException(
                        "traya.clock.real-start-ms, sim-start-ms and speed must be set together");
            }
            // negated so NaN is rejected too
            if (speed != null && !(speed > 0 && Double.isFinite(speed))) {
                throw new IllegalArgumentException("traya.clock.speed must be positive and finite, was " + speed);
            }
        }
    }

    private final ClockProperties properties;

    ClockWiring(ClockProperties properties) {
        this.properties = properties;
    }

    @Bean
    Clock clock() {
        return properties.speed() == null
                ? Clock.systemUTC()
                : new ScaledClock(
                        Clock.systemUTC(), properties.realStartMs(), properties.simStartMs(), properties.speed());
    }

    /** Real delay that lasts {@code clockMillis} on the clock; {@code @Scheduled} only knows real time. */
    public long realMillis(long clockMillis) {
        return properties.speed() == null ? clockMillis : Math.max(1, Math.round(clockMillis / properties.speed()));
    }
}
