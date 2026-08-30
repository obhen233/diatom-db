package com.github.obhen233.sync;

/**
 * 同步重试（P30 慢吐）：指数退避 {@code base * 2^(attempt-1)}（封顶 {@code maxDelayMs}）。
 * 失败批不推进水位（由 SyncEngine 在 {@code applyBatch} 全部成功后统一写水位），
 * 重试天然满足 at-least-once。
 */
public final class SyncRetry {

    private final long baseDelayMs;
    private final long maxDelayMs;
    private final int maxAttempts;

    public SyncRetry(long baseDelayMs, long maxDelayMs, int maxAttempts) {
        this.baseDelayMs = baseDelayMs;
        this.maxDelayMs = maxDelayMs;
        this.maxAttempts = Math.max(1, maxAttempts);
    }

    /** 默认：100ms 起、30s 封顶、最多 5 次。 */
    public static SyncRetry defaults() {
        return new SyncRetry(100, 30_000, 5);
    }

    /** 第 {@code attempt} 次重试（从 1 起）的退避延迟。 */
    public long delayMs(int attempt) {
        if (attempt <= 1) {
            return baseDelayMs;
        }
        long d = baseDelayMs;
        for (int i = 1; i < attempt; i++) {
            d = Math.min(d * 2, maxDelayMs);
            if (d >= maxDelayMs) {
                break;
            }
        }
        return d;
    }

    /** 睡眠退避（中断时恢复中断标志，不抛）。 */
    public void backoff(int attempt) {
        long d = delayMs(attempt);
        if (d <= 0) {
            return;
        }
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 以退避重试执行 {@code op}（attempt 从 1 起）；耗尽量仍失败则抛最后一次异常。 */
    public <T> T run(SyncOp<T> op) throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return op.run();
            } catch (Exception e) {
                last = e;
                if (attempt < maxAttempts) {
                    backoff(attempt);
                }
            }
        }
        throw last == null ? new IllegalStateException("no attempt executed") : last;
    }

    /** 可重试操作。 */
    @FunctionalInterface
    public interface SyncOp<T> {
        T run() throws Exception;
    }
}
