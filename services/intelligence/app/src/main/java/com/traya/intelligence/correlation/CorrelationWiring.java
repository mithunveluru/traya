package com.traya.intelligence.correlation;

import com.traya.intelligence.dependency.DependencyGraph;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration
@EnableConfigurationProperties(CorrelationWiring.CorrelationProperties.class)
class CorrelationWiring {

    /** Weights and windows are config, not code (ARCHITECTURE §3.3 / first-principles guide). */
    @ConfigurationProperties(prefix = "traya.correlation")
    record CorrelationProperties(
            ScoringWeights weights, Long lookbackMillis, Long extendedLookbackMillis, Long settleMillis) {

        CorrelationProperties {
            weights = weights == null ? ScoringWeights.DEFAULT : weights;
            lookbackMillis = lookbackMillis == null ? 15 * 60_000L : lookbackMillis;
            extendedLookbackMillis = extendedLookbackMillis == null ? 30 * 60_000L : extendedLookbackMillis;
            settleMillis = settleMillis == null ? 2 * 60_000L : settleMillis;
        }
    }

    // defining any DataSource bean turns off Boot's auto-config, so the primary
    // (Postgres control-plane) pair must be declared explicitly alongside ClickHouse
    @Bean
    @org.springframework.context.annotation.Primary
    @ConfigurationProperties("spring.datasource")
    org.springframework.boot.autoconfigure.jdbc.DataSourceProperties primaryDataSourceProperties() {
        return new org.springframework.boot.autoconfigure.jdbc.DataSourceProperties();
    }

    @Bean
    @org.springframework.context.annotation.Primary
    DataSource dataSource(org.springframework.boot.autoconfigure.jdbc.DataSourceProperties properties) {
        return properties.initializeDataSourceBuilder().build();
    }

    @Bean
    @org.springframework.context.annotation.Primary
    JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    // second datasource: telemetry reads go to ClickHouse, control plane stays on the primary
    @Bean(name = "clickhouseDataSource")
    DataSource clickhouseDataSource(
            @Value("${traya.clickhouse.url}") String url,
            @Value("${traya.clickhouse.username}") String username,
            @Value("${traya.clickhouse.password}") String password) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        config.setMaximumPoolSize(4);
        config.setConnectionTimeout(3_000);
        // lazy init: a ClickHouse outage degrades correlation, it must not block boot
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }

    @Bean(name = "clickhouseJdbcTemplate")
    JdbcTemplate clickhouseJdbcTemplate(@Qualifier("clickhouseDataSource") DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    /** Exposed as a bean so the settings surface can report the live weights. */
    @Bean
    ScoringWeights scoringWeights(CorrelationProperties properties) {
        return properties.weights();
    }

    @Bean
    CorrelationEngine correlationEngine(
            ChangeEventSource changes,
            SeriesStatsSource series,
            ErrorSpanSource errorSpans,
            DependencyGraph graph,
            CorrelationProperties properties) {
        return new DefaultCorrelationEngine(
                changes,
                series,
                errorSpans,
                graph,
                properties.weights(),
                properties.lookbackMillis(),
                properties.extendedLookbackMillis(),
                properties.settleMillis());
    }
}
