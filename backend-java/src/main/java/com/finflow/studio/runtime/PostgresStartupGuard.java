package com.finflow.studio.runtime;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.jdbc.autoconfigure.ApplicationDataSourceScriptDatabaseInitializer;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/**
 * Serialize Boot's schema scripts AND the singleton seed/migration hooks that follow them.
 * A session lock must never be returned to a connection pool. Closing this one dedicated
 * PostgreSQL session releases the lock on success, refresh failure or process death.
 */
@Component
final class PostgresStartupGuard implements BeanPostProcessor, SmartInitializingSingleton, DisposableBean {
    private static final String KEY = "(198718021, hashtext(current_schema()))";
    private final Environment environment;
    private Connection session;

    PostgresStartupGuard(Environment environment) {
        this.environment = environment;
    }

    @Override
    public Object postProcessBeforeInitialization(Object bean, String name) {
        if (!(bean instanceof ApplicationDataSourceScriptDatabaseInitializer)) return bean;
        var url = environment.getRequiredProperty("spring.datasource.url");
        if (!url.startsWith("jdbc:postgresql:")) return bean;
        var properties = new Properties();
        properties.setProperty("user", environment.getRequiredProperty("spring.datasource.username"));
        properties.setProperty("password", environment.getProperty("spring.datasource.password", ""));
        properties.setProperty("connectTimeout", "10");
        try {
            session = DriverManager.getConnection(url, properties);
            try (var sql = session.createStatement()) {
                sql.setQueryTimeout(120);
                sql.execute("select pg_advisory_lock" + KEY);
            }
            return bean;
        } catch (SQLException ex) {
            destroy();
            throw new IllegalStateException("无法获得 PostgreSQL 启动锁，请检查上一实例的初始化和数据库连接", ex);
        }
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (session == null) return;
        try (var sql = session.createStatement()) {
            sql.setQueryTimeout(10);
            try (var result = sql.executeQuery("select pg_advisory_unlock" + KEY)) {
                if (!result.next() || !result.getBoolean(1))
                    throw new IllegalStateException("PostgreSQL 启动锁已失效，请检查会话连接");
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("PostgreSQL 启动锁会话已失效", ex);
        } finally {
            destroy();
        }
    }

    @Override
    public void destroy() {
        if (session == null) return;
        try { session.close(); }
        catch (SQLException ex) { throw new IllegalStateException("无法关闭 PostgreSQL 启动锁会话", ex); }
        finally { session = null; }
    }
}
