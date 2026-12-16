package com.finflow.studio.teamops;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

/** Default to each test's H2 configuration. The PostgreSQL verifier starts a fresh local cluster. */
public abstract class TeamDatabaseTest {
    @DynamicPropertySource
    static void testDatabase(DynamicPropertyRegistry properties) throws SQLException {
        var port = System.getenv("TEAMOPS_TEST_PG_PORT");
        if (port == null) return;
        int number = Integer.parseInt(port);
        String password = System.getenv("TEAMOPS_TEST_PG_PASSWORD");
        if (number < 1024 || number > 65535 || password == null || password.length() < 32)
            throw new IllegalStateException("Run scripts/verify-teamops-postgres.py to create an isolated cluster");
        String url = "jdbc:postgresql://127.0.0.1:" + number + "/postgres";
        String schema = "teamops_" + UUID.randomUUID().toString().replace("-", "");
        // No fallback to the public schema, including during schema.sql initialization.
        try (var connection = DriverManager.getConnection(url, "teamops_verifier", password);
             var sql = connection.createStatement()) {
            sql.execute("create schema " + schema);
        }
        properties.add("spring.datasource.url", () -> url + "?currentSchema=" + schema);
        properties.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        properties.add("spring.datasource.username", () -> "teamops_verifier");
        properties.add("spring.datasource.password", () -> password);
    }
}
