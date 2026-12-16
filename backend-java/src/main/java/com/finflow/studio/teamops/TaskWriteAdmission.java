package com.finflow.studio.teamops;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Keep authenticated write bursts waiting outside JDBC and the transaction. This limiter
 * protects THIS node's pool. Database locks and request keys remain authoritative across nodes.
 */
@Component
final class TaskWriteAdmission {
    private final Semaphore outstanding;
    private final Semaphore running;
    private final Semaphore[] exclusive = new Semaphore[64];
    private final long waitNanos;
    private final Counter rejected;
    private final io.micrometer.core.instrument.Timer waiting;

    TaskWriteAdmission(@Value("${spring.datasource.hikari.maximum-pool-size:10}") int pool,
                       @Value("${finflow.teamops.max-pending-task-writes:1500}") int limit,
                       @Value("${finflow.teamops.task-write-wait-ms:22000}") long waitMs,
                       MeterRegistry metrics) {
        if (limit < 1 || waitMs < 1) throw new IllegalArgumentException("任务排队容量与等待时间必须为正数");
        int workers = Math.max(1,pool - Math.max(2,pool / 3));
        outstanding = new Semaphore(limit);
        running = new Semaphore(workers,true);
        for (int i=0;i<exclusive.length;i++) exclusive[i] = new Semaphore(1,true);
        waitNanos = TimeUnit.MILLISECONDS.toNanos(waitMs);
        rejected = metrics.counter("teamops.writes.rejected");
        waiting = metrics.timer("teamops.writes.wait");
        metrics.gauge("teamops.writes.outstanding",outstanding,s -> limit - s.availablePermits());
        metrics.gauge("teamops.writes.active",running,s -> workers - s.availablePermits());
    }

    static final class Busy extends RuntimeException {}

    private Busy busy() {
        rejected.increment();
        return new Busy();
    }

    <T> T call(String tenant, boolean independent, Supplier<T> action) {
        if (!outstanding.tryAcquire()) throw busy();
        long start = System.nanoTime();
        // Don't let requests known to require an exclusive tenant lock pin all slots.
        // Stripes have a fixed footprint even under requests for many nonexistent tenants.
        Semaphore stripe = independent ? null : exclusive[Math.floorMod(tenant.hashCode(),exclusive.length)];
        boolean reserved = false;
        boolean admitted = false;
        try {
            if (stripe!=null && !(reserved = stripe.tryAcquire(waitNanos,TimeUnit.NANOSECONDS))) throw busy();
            long remaining = waitNanos - (System.nanoTime()-start);
            if (remaining <= 0 || !(admitted = running.tryAcquire(remaining,TimeUnit.NANOSECONDS))) throw busy();
            waiting.record(System.nanoTime()-start,TimeUnit.NANOSECONDS);
            return action.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw busy();
        } finally {
            if (admitted) running.release();
            if (reserved) stripe.release();
            outstanding.release();
        }
    }
}
