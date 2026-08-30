package com.github.obhen233.cluster.raft;

import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 随机化选举超时（P19 集群）：每次 {@link #reset()} 在 [minMs, maxMs] 内随机取一个超时点。
 * 用 {@code ThreadLocalRandom} 避免共享 Random 的并发竞争。
 */
public final class ElectionTimer {

    private final int minMs;
    private final int maxMs;
    private volatile long deadlineNanos;

    public ElectionTimer(int minMs, int maxMs) {
        this.minMs = minMs;
        this.maxMs = maxMs;
        reset();
    }

    /** 重置超时点为随机未来时刻（跟随状态切换/心跳/投票授予时调用）。 */
    public void reset() {
        int span = maxMs - minMs;
        int rand = span <= 0 ? 0 : ThreadLocalRandom.current().nextInt(span + 1);
        this.deadlineNanos = System.nanoTime() + (minMs + rand) * 1_000_000L;
    }

    /** 是否已超时（候选/追随者需发起/重试选举）。 */
    public boolean expired() {
        return System.nanoTime() >= deadlineNanos;
    }
}
