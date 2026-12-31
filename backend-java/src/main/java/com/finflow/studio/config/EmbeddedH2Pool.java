package com.finflow.studio.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.stereotype.Component;

/**
 * H2 2.4.240 can retain the schema session in the comparator for a CHECK IN
 * constraint. Retiring that physical connection then breaks otherwise valid
 * task writes (23514 wrapping 90098). Keep embedded connections for the
 * lifetime of the application. Hikari still closes the pool on shutdown.
 */
@Component
final class EmbeddedH2Pool implements BeanPostProcessor {
    @Override
    public Object postProcessBeforeInitialization(Object bean, String name) {
        if (bean instanceof HikariDataSource pool && !pool.isRunning()) {
            String url = pool.getJdbcUrl();
            if (url != null && (url.startsWith("jdbc:h2:file:") || url.startsWith("jdbc:h2:mem:"))) {
                pool.setMaxLifetime(0);
                pool.setIdleTimeout(0);
            }
        }
        return bean;
    }
}
