package com.finflow.studio.runtime;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** Fixed-delay jobs share a single thread on Spring's virtual-thread scheduler.
 * Keep time-sensitive renewals separate from scanners, SMTP and other external calls. */
@Configuration(proxyBeanMethods = false)
class ClusterScheduling {
    @Bean
    TaskScheduler taskScheduler() {
        return pool("studio-scan-", 4);
    }

    @Bean
    TaskScheduler leaseScheduler() {
        return pool("studio-renew-", 2);
    }

    private static TaskScheduler pool(String prefix, int threads) {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix(prefix);
        scheduler.setPoolSize(threads);
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }
}
