package com.finflow.studio.assistant;

import java.time.Duration;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Keep the coordinator running until publication succeeds or compilation fails. */
final class BrowserFinalizationAwaiter {
    static Map<String, Object> await(Supplier<Map<String, Object>> status, BooleanSupplier canceled,
                                     Duration timeout, Duration interval) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            if (canceled.getAsBoolean() || Thread.currentThread().isInterrupted())
                throw new IllegalStateException("已停止等待流程修复，未重新执行业务");
            var task = status.get();
            if (!"FINALIZING".equals(task.get("procedureState"))) return task;
            if (System.nanoTime() >= deadline)
                throw new IllegalStateException("流程整理尚未完成，暂不能报告修复成功；已有成果保留，请稍后查看原任务状态");
            try { Thread.sleep(Math.min(interval.toMillis(), Math.max(1, (deadline - System.nanoTime()) / 1_000_000))); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("已停止等待流程修复，未重新执行业务", e);
            }
        }
    }
}
