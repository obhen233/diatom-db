package com.github.obhen233.sync;

import com.github.obhen233.backup.BinlogEntry;
import com.github.obhen233.common.Log;
import com.github.obhen233.engine.StorageEngine;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * 行存 → 列存实时 CDC 同步（P18-A）：读行式源引擎 binlog 的已提交变更流
 * {@code (水位, durablePosition]}，经 {@link ReplayApplier} 幂等应用到列式目标引擎，
 * 整批成功后推进水位 —— at-least-once + 幂等收敛（断点续传）。
 * <p>
 * 与 {@link SyncEngine}（面向 JDBC/H2 外部目标）的区别：本类目标也是本引擎（StorageEngine），
 * 直接引擎级调用（无 SQL/网络），且始终以 binlog 记录载荷为准建表/写行。
 * <p>
 * 水位：{@code sync/<job>.cdc.wm}（{@link SyncWatermark}，临时文件+原子重写）；
 * 重开同 dbPath 新实例读到上次水位，无新变更 no-op。
 */
public final class CdcSync implements AutoCloseable {

    private static final Logger LOG = Log.get(CdcSync.class);

    private final StorageEngine rowSource;
    private final StorageEngine colTarget;
    private final ChangeReader reader;
    private final SyncWatermark watermark;
    private long lastSyncedLsn;

    /** 默认作业名 "cdc"。 */
    public CdcSync(StorageEngine rowSource, StorageEngine colTarget, Path dbPath) throws IOException {
        this(rowSource, colTarget, dbPath, "cdc");
    }

    /**
     * @param job 作业名（水位文件名 {@code sync/<job>.cdc.wm}，多作业互不干扰）
     */
    public CdcSync(StorageEngine rowSource, StorageEngine colTarget, Path dbPath, String job) throws IOException {
        this.rowSource = rowSource;
        this.colTarget = colTarget;
        this.reader = new ChangeReader(rowSource); // 要求 rowSource.binlogManager()!=null
        this.watermark = new SyncWatermark(dbPath, job + ".cdc.wm");
        this.lastSyncedLsn = watermark.read();
        LOG.debug("cdc sync {} opened at watermark {}", job, lastSyncedLsn);
    }

    /** 当前水位（上次成功同步位点）。 */
    public long watermark() {
        return lastSyncedLsn;
    }

    /** 源端已落盘位点（本次同步上限）。 */
    public long targetPosition() {
        return reader.durablePosition();
    }

    /** 源引擎（测试/调试）。 */
    public StorageEngine source() {
        return rowSource;
    }

    /** 目标引擎（测试/调试）。 */
    public StorageEngine target() {
        return colTarget;
    }

    /**
     * 同步一次：读 {@code (lastSyncedLsn, durablePosition]} → 幂等应用 → 目标 flush →
     * 推进水位。无新变更返回空统计；失败抛异常（水位不动，下次重推幂等）。
     */
    public CdcStats syncOnce() throws IOException {
        long toLsn = reader.durablePosition();
        if (toLsn <= lastSyncedLsn) {
            return CdcStats.empty();
        }
        List<BinlogEntry> entries = reader.read(lastSyncedLsn, toLsn);
        if (entries.isEmpty()) {
            return CdcStats.empty();
        }
        CdcStats stats = new CdcStats();
        stats.entriesRead = entries.size();
        for (BinlogEntry e : entries) {
            switch (e.type()) {
                case INSERT:
                case UPDATE:
                case DELETE:
                    stats.dmlApplied++;
                    break;
                case CREATE_TABLE:
                case DROP_TABLE:
                case TRUNCATE:
                case ALTER_TABLE:
                case RENAME_TABLE:
                case CREATE_INDEX:
                case DROP_INDEX:
                    stats.ddlApplied++;
                    break;
                default:
                    break;
            }
        }
        ReplayApplier.apply(colTarget, entries);
        colTarget.flush();
        watermark.write(toLsn);
        lastSyncedLsn = toLsn;
        stats.lastLsn = toLsn;
        LOG.debug("cdc sync pushed {} entries -> lsn {}", stats.entriesRead, toLsn);
        return stats;
    }

    /** 无持久的排他资源（水位文件即状态）；为 AutoCloseable 完整性提供。 */
    @Override
    public void close() {
    }

    /** 一次同步的统计。 */
    public static final class CdcStats {
        public int entriesRead;
        public int dmlApplied;
        public int ddlApplied;
        public long lastLsn;

        public static CdcStats empty() {
            return new CdcStats();
        }

        @Override
        public String toString() {
            return "CdcStats{entries=" + entriesRead + ", dml=" + dmlApplied
                    + ", ddl=" + ddlApplied + ", lastLsn=" + lastLsn + '}';
        }
    }
}
