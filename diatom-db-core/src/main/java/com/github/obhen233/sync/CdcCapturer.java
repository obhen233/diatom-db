package com.github.obhen233.sync;

import com.github.obhen233.common.Log;
import org.slf4j.Logger;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * CDC 捕获守护线程（P18-A）：以固定间隔周期调用 {@link CdcSync#syncOnce()}，把行存
 * 变更持续投递到列存目标。异常被捕获（catch Throwable）续跑——单次失败不终止守护。
 * <p>
 * 生命周期：{@link #start()} 后 daemon 调度器固定间隔执行；{@link #stop()} 关闭调度器
 * （同步一次在途回调不受影响）；{@link #close()} 等价 stop。
 */
public final class CdcCapturer implements AutoCloseable {

    private static final Logger LOG = Log.get(CdcCapturer.class);

    private final CdcSync sync;
    private final long intervalMs;
    private final ScheduledExecutorService scheduler;
    private volatile boolean running;
    private volatile CdcSync.CdcStats lastStats;

    public CdcCapturer(CdcSync sync, long intervalMs) {
        if (sync == null) {
            throw new IllegalArgumentException("sync must be non-null");
        }
        if (intervalMs <= 0) {
            throw new IllegalArgumentException("intervalMs must be > 0");
        }
        this.sync = sync;
        this.intervalMs = intervalMs;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cdc-capturer");
            t.setDaemon(true);
            return t;
        });
    }

    /** 启动守护：先立即同步一次，再按固定间隔续跑。 */
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        scheduler.scheduleWithFixedDelay(this::runOnce, 0, intervalMs, TimeUnit.MILLISECONDS);
    }

    private void runOnce() {
        try {
            CdcSync.CdcStats s = sync.syncOnce();
            if (s.entriesRead > 0) {
                lastStats = s;
            }
        } catch (Throwable t) {
            LOG.warn("cdc capturer: syncOnce failed: {}", t.toString());
        }
    }

    /** 停止守护（调度器优雅关闭：在途 syncOnce 正常跑完，不再续排；awaitTermination 防竞态）。
     *  不能用 shutdownNow：会 interrupt 守护线程，若在途 syncOnce 正在做 FileChannel I/O
     *  （读 binlog / 写目标引擎 AOF），中断式通道机制会把通道关闭，后续引擎 close 抛
     *  ClosedChannelException（同 EventScheduler.close 的教训）。 */
    public void stop() {
        running = false;
        scheduler.shutdown();
        try {
            scheduler.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public boolean isRunning() {
        return running;
    }

    /** 最近一次非空同步统计；尚未有变更时为 null。 */
    public CdcSync.CdcStats lastStats() {
        return lastStats;
    }

    @Override
    public void close() {
        stop();
    }
}
