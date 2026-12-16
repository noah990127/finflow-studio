package com.finflow.studio.teamops;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

class TaskWriteAdmissionTest {
    @Test void boundedWaitNeverStartsRejectedWorkAndReleasesSlotsOnFailure() throws Exception {
        var metrics = new SimpleMeterRegistry();
        try {
            var limiter = new TaskWriteAdmission(5,2,75,metrics);
            var ready = new CountDownLatch(1);
            var finish = new CountDownLatch(1);
            Thread writer = Thread.startVirtualThread(() -> limiter.call("A",false,() -> {
                ready.countDown();
                try { finish.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return true;
            }));
            try {
                assertThat(ready.await(3,TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> limiter.call("A",false,() -> fail("must not enter")))
                        .isInstanceOf(TaskWriteAdmission.Busy.class);
                assertThat(limiter.call("B",false,() -> true)).isTrue();
                assertThatThrownBy(() -> limiter.call("A",true,() -> {
                    assertThatThrownBy(() -> limiter.call("B",true,() -> fail("queue full")))
                            .isInstanceOf(TaskWriteAdmission.Busy.class);
                    throw new IllegalArgumentException("rollback");
                })).isInstanceOf(IllegalArgumentException.class);
                assertThat(metrics.get("teamops.writes.rejected").counter().count()).isEqualTo(2);
            } finally {
                finish.countDown();
                writer.join();
            }
            assertThat(limiter.call("A",false,() -> true)).isTrue();
            assertThat(metrics.get("teamops.writes.outstanding").gauge().value()).isZero();
            assertThat(metrics.get("teamops.writes.active").gauge().value()).isZero();
        } finally {
            metrics.close();
        }
    }
}
