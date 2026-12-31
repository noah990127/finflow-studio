package com.finflow.studio.config;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class EmbeddedH2PoolTest {
    private HikariDataSource configured(String url) {
        var pool = new HikariDataSource();
        pool.setJdbcUrl(url);
        pool.setMaxLifetime(30_000);
        pool.setIdleTimeout(15_000);
        pool.setMinimumIdle(1);
        pool.setMaximumPoolSize(3);
        return pool;
    }

    @Test
    void keepsTheSchemaSessionAliveAndDoesNotRelaxTaskConstraints() throws Exception {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(EmbeddedH2Pool.class);
            context.registerBean(HikariDataSource.class, () -> configured("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL"));
            context.refresh();
            var pool = context.getBean(HikariDataSource.class);
            assertEquals(0, pool.getMaxLifetime());
            assertEquals(0, pool.getIdleTimeout());
            assertEquals(3, pool.getMaximumPoolSize());
            try (var schema = pool.getConnection(); var writer = pool.getConnection();
                 var init = schema.createStatement(); var update = writer.createStatement()) {
                init.execute("create table tasks(priority varchar(2) check(priority in ('P0','P1','P2','P3')))");
                init.execute("insert into tasks values('P2')");
                schema.close(); // Return to the pool while a different connection writes.
                assertEquals(1, update.executeUpdate("update tasks set priority='P1'"));
                assertEquals("23513", assertThrows(SQLException.class,
                        () -> update.executeUpdate("update tasks set priority='P9'")).getSQLState());
            }
        }
    }

    @Test
    void onlyChangesEmbeddedDataSources() {
        var policy = new EmbeddedH2Pool();
        try (var local = configured("jdbc:h2:file:./data/finflow;MODE=PostgreSQL")) {
            assertSame(local, policy.postProcessBeforeInitialization(local, "local"));
            assertEquals(0, local.getMaxLifetime());
            assertEquals(0, local.getIdleTimeout());
        }
        for (String url : new String[]{"jdbc:postgresql://localhost/studio", "jdbc:mysql://localhost/studio",
                "jdbc:h2:tcp://localhost/studio", "jdbc:h2:ssl://localhost/studio"}) {
            try (var remote = configured(url)) {
                policy.postProcessBeforeInitialization(remote, "external");
                assertEquals(30_000, remote.getMaxLifetime());
                assertEquals(15_000, remote.getIdleTimeout());
            }
        }
    }
}
