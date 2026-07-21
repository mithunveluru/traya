package com.traya.security;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Applies the real control-plane migrations to a test container, so schema
 * drift breaks the integration tests. Walks up to the repo root, so it does
 * not care how deep the calling module sits.
 */
public final class TestMigrations {

    private TestMigrations() {}

    public static void applyPostgres(String jdbcUrl, String username, String password) throws Exception {
        String sql = readAll(repoRoot().resolve("infrastructure/migrations/postgres"));
        try (var connection = DriverManager.getConnection(jdbcUrl, username, password);
                var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    public static void applyClickHouse(String jdbcUrl, String username, String password) throws Exception {
        String sql = readAll(repoRoot().resolve("infrastructure/migrations/clickhouse"));
        try (var connection = DriverManager.getConnection(jdbcUrl, username, password);
                var statement = connection.createStatement()) {
            for (String stmt : sql.split(";")) {
                if (!stmt.isBlank()) {
                    statement.execute(stmt);
                }
            }
        }
    }

    private static String readAll(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.toString().endsWith(".sql"))
                    .sorted()
                    .map(TestMigrations::read)
                    .collect(Collectors.joining("\n"));
        }
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null && !Files.isDirectory(dir.resolve("infrastructure/migrations"))) {
            dir = dir.getParent();
        }
        if (dir == null) {
            throw new IllegalStateException("infrastructure/migrations not found above the working directory");
        }
        return dir;
    }
}
