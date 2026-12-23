package com.traya.intelligence;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ClockWiringTest {

    private static final String REAL_START = "TRAYA_CLOCK_REAL_START_MS=1700000000000";
    private static final String SIM_START = "TRAYA_CLOCK_SIM_START_MS=1000000000000";

    // loads application.yml, so the environment variable names are covered too
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(ClockWiring.class);

    @Test
    void withoutConfigurationTheClockIsTheSystemClock() {
        context.run(ctx -> {
            assertThat(ctx.getBean(Clock.class)).isEqualTo(Clock.systemUTC());
            assertThat(ctx.getBean(ClockWiring.class).realMillis(15_000)).isEqualTo(15_000);
        });
    }

    @Test
    void blankVariablesCountAsUnset() {
        context.withSystemProperties("TRAYA_CLOCK_REAL_START_MS=", "TRAYA_CLOCK_SIM_START_MS=", "TRAYA_CLOCK_SPEED=")
                .run(ctx -> assertThat(ctx.getBean(Clock.class)).isEqualTo(Clock.systemUTC()));
    }

    @Test
    void configuredClockRunsFromSimulatedStartAtTheGivenSpeed() {
        context.withSystemProperties(REAL_START, SIM_START, "TRAYA_CLOCK_SPEED=60")
                .run(ctx -> {
                    long before = System.currentTimeMillis();
                    long simulated = ctx.getBean(Clock.class).millis();
                    long after = System.currentTimeMillis();
                    assertThat(simulated)
                            .isBetween(
                                    1_000_000_000_000L + (before - 1_700_000_000_000L) * 60,
                                    1_000_000_000_000L + (after - 1_700_000_000_000L) * 60);
                    assertThat(ctx.getBean(ClockWiring.class).realMillis(15_000))
                            .isEqualTo(250);
                });
    }

    @Test
    void elapsedTimeIsScaledIncludingFractionsAndTimeBeforeTheStart() {
        assertThat(simulatedMillis(10_000, 2.5)).isEqualTo(1_025_000);
        assertThat(simulatedMillis(10_000, 0.5)).isEqualTo(1_005_000);
        assertThat(simulatedMillis(0, 60)).isEqualTo(1_000_000);
        assertThat(simulatedMillis(-1_000, 60)).isEqualTo(940_000);
    }

    private static long simulatedMillis(long realElapsed, double speed) {
        Clock real = Clock.fixed(Instant.ofEpochMilli(5_000_000 + realElapsed), ZoneOffset.UTC);
        return new ScaledClock(real, 5_000_000, 1_000_000, speed).millis();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "NaN", "Infinity"})
    void aSpeedThatIsNotPositiveAndFiniteFailsTheBoot(String speed) {
        context.withSystemProperties(REAL_START, SIM_START, "TRAYA_CLOCK_SPEED=" + speed)
                .run(ctx -> assertThat(ctx).getFailure().rootCause().hasMessageContaining("traya.clock.speed"));
    }

    @ParameterizedTest
    @ValueSource(strings = {REAL_START, SIM_START, "TRAYA_CLOCK_SPEED=60"})
    void aPartialConfigurationFailsTheBoot(String only) {
        context.withSystemProperties(only)
                .run(ctx -> assertThat(ctx).getFailure().rootCause().hasMessageContaining("set together"));
    }
}
