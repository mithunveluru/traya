package com.traya.apibff;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

@Configuration
class BffWiring {

    // defining any DataSource bean disables Boot's auto-config, so the primary
    // (Postgres control-plane) pair is declared explicitly alongside ClickHouse
    @Bean
    @Primary
    @ConfigurationProperties("spring.datasource")
    DataSourceProperties primaryDataSourceProperties() {
        return new DataSourceProperties();
    }

    @Bean
    @Primary
    DataSource dataSource(DataSourceProperties properties) {
        return properties.initializeDataSourceBuilder().build();
    }

    @Bean
    @Primary
    JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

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
        // lazy init: a ClickHouse outage degrades replay, it must not block boot
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }

    @Bean(name = "clickhouseJdbcTemplate")
    JdbcTemplate clickhouseJdbcTemplate(@Qualifier("clickhouseDataSource") DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    /** Sync query fan-out to the intelligence tier (ARCHITECTURE §2.1 API → Intel). */
    @Bean
    RestClient intelligenceClient(@Value("${traya.intelligence.url}") String baseUrl) {
        return RestClient.builder().baseUrl(baseUrl).build();
    }
}
