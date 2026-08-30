package com.github.obhen233.etl;

import com.github.obhen233.backup.BinlogManager;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.sync.SyncWatermark;

import java.io.IOException;
import java.nio.file.Path;

/**
 * 清洗调度（P30 M3）：持作业 + 引擎 + binlog + 作业水位 {@code sync/<job>.clean}。
 * <ul>
 *   <li>{@link #runOnce()}：全量清洗，结束后水位推进到 binlog 已落盘位点
 *       （后续增量从该水位起，全量期间的变更不漏）；</li>
 *   <li>{@link #runIncrementalOnce()}：有源表新变更（{@code toLsn > 水位}）才执行行级增量，
 *       成功后推进水位；否则 no-op 返回 0。</li>
 * </ul>
 */
public final class CleanScheduler {

    private final CleanJob job;
    private final StorageEngine engine;
    private final BinlogManager binlog;
    private final SyncWatermark watermark;

    /** @param dbPath 水位文件所在库目录（与引擎同 dbPath）。 */
    public CleanScheduler(CleanJob job, StorageEngine engine, Path dbPath) {
        this.job = job;
        this.engine = engine;
        this.binlog = engine.binlogManager();
        if (binlog == null) {
            throw new IllegalArgumentException(
                    "CleanScheduler requires an engine with binlog (binlogManager() == null)");
        }
        this.watermark = new SyncWatermark(dbPath, job.name() + ".clean");
    }

    /** 当前水位。 */
    public long watermark() throws IOException {
        return watermark.read();
    }

    /** 全量清洗一次；返回处理行数，并把水位推进到已落盘位点。 */
    public long runOnce() throws IOException {
        long n = job.run(engine);
        watermark.write(binlog.durablePosition());
        return n;
    }

    /** 增量清洗一次：有新变更才执行；返回处理主键数（无新变更返回 0）。 */
    public long runIncrementalOnce() throws IOException {
        long fromLsn = watermark.read();
        long toLsn = binlog.durablePosition();
        if (toLsn <= fromLsn) {
            return 0;
        }
        long n = job.runIncremental(engine, binlog, fromLsn, toLsn);
        watermark.write(toLsn);
        return n;
    }
}
