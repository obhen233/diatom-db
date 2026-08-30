package com.github.obhen233.sync;

import com.github.obhen233.backup.BinlogEntry;
import com.github.obhen233.common.Log;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowCodec;
import com.github.obhen233.type.Schema;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 增量同步引擎（P30 M2）：读 binlog 已提交变更流 {@code (水位, durablePosition]}，
 * 按表分组批推目标库，整批提交成功后才推进水位 —— at-least-once + 目标端 PK 幂等去重。
 * <ul>
 *   <li>DDL：CREATE_TABLE→建表（schema 取记录载荷）、DROP_TABLE→drop、TRUNCATE→truncate；
 *       ALTER/RENAME/CREATE_INDEX/DROP_INDEX→跳过+警告（schema 演进属 M3）；</li>
 *   <li>DML：INSERT/UPDATE→upsert/append；DELETE→OLTP 删目标、BI 跳过+警告；</li>
 *   <li>多目标：每目标独立水位/独立 TargetWriter/独立消费，互不干扰；</li>
 *   <li>失败：退避重试（{@link SyncRetry}），整批回滚后重推；水位只在成功后前移。</li>
 * </ul>
 */
public final class SyncEngine implements AutoCloseable {

    private static final Logger LOG = Log.get(SyncEngine.class);

    private final SyncTarget target;
    private final ChangeReader reader;
    private final TargetWriter writer;
    private final SyncWatermark watermark;
    private final SyncRetry retry;
    private long lastSyncedLsn;

    /**
     * @param source 源引擎（须启用 binlog，如 row_disk/row_mem）
     * @param target 目标配置
     * @param dbPath 水位/进度文件所在库目录（与源引擎同 dbPath）
     */
    public SyncEngine(StorageEngine source, SyncTarget target, Path dbPath)
            throws SQLException, IOException {
        this.target = target;
        this.reader = new ChangeReader(source);
        this.writer = new TargetWriter(target);
        this.watermark = new SyncWatermark(dbPath, target.targetId() + ".wm");
        this.retry = SyncRetry.defaults();
        this.lastSyncedLsn = watermark.read();
        LOG.debug("sync engine {} opened at watermark {}", target.targetId(), lastSyncedLsn);
    }

    /** 当前水位（上次成功同步位点）。 */
    public long watermark() {
        return lastSyncedLsn;
    }

    /** 源端已落盘位点（本次同步上限）。 */
    public long targetPosition() {
        return reader.durablePosition();
    }

    /**
     * 同步一次：读 {@code (lastSyncedLsn, durablePosition]} → 批推 → 成功推进水位。
     * 无新变更返回空统计；失败抛异常（水位不动，下次重推幂等）。
     */
    public SyncStats syncOnce() throws Exception {
        long toLsn = reader.durablePosition();
        if (toLsn <= lastSyncedLsn) {
            return SyncStats.empty();
        }
        List<BinlogEntry> entries = reader.read(lastSyncedLsn, toLsn);
        if (entries.isEmpty()) {
            return SyncStats.empty();
        }
        SyncStats stats = retry.run(() -> applyBatch(entries));
        watermark.write(toLsn);
        lastSyncedLsn = toLsn;
        LOG.debug("sync {} pushed {} entries -> lsn {}", target.targetId(), stats.entriesRead, toLsn);
        return stats;
    }

    /** 应用一批变更（按表分组、组内保 LSN 序）；整批 flush 提交。 */
    private SyncStats applyBatch(List<BinlogEntry> entries) throws SQLException {
        Map<String, List<BinlogEntry>> byTable = new LinkedHashMap<>();
        for (BinlogEntry e : entries) {
            byTable.computeIfAbsent(e.table(), k -> new ArrayList<>()).add(e);
        }
        SyncStats stats = new SyncStats();
        stats.entriesRead = entries.size();
        for (Map.Entry<String, List<BinlogEntry>> me : byTable.entrySet()) {
            String table = me.getKey();
            Schema schema = null;
            for (BinlogEntry e : me.getValue()) {
                switch (e.type()) {
                    case CREATE_TABLE:
                        schema = RowCodec.decodeSchema(BinlogEntry.decodeSchemaFromCreateTable(e.value()));
                        writer.createTableIfAbsent(schema, table);
                        stats.ddlApplied++;
                        break;
                    case DROP_TABLE:
                        writer.dropTable(table);
                        schema = null;
                        stats.ddlApplied++;
                        break;
                    case TRUNCATE:
                        writer.truncate(table);
                        stats.ddlApplied++;
                        break;
                    case ALTER_TABLE:
                    case RENAME_TABLE:
                    case CREATE_INDEX:
                    case DROP_INDEX:
                        LOG.warn("sync {}: skip {} for table {} (schema evolution is M3)",
                                target.targetId(), e.type(), table);
                        break;
                    case INSERT:
                    case UPDATE:
                        if (schema == null) {
                            schema = reader.schema(table);
                        }
                        if (schema == null) {
                            throw new IllegalStateException("no schema for table " + table);
                        }
                        writer.upsert(table, schema, reader.decodeRow(e));
                        stats.dmlApplied++;
                        break;
                    case DELETE:
                        if (target.mode() == SyncTarget.Mode.BI) {
                            LOG.warn("sync {}: BI skip DELETE for table {}", target.targetId(), table);
                        } else {
                            if (schema == null) {
                                schema = reader.schema(table);
                            }
                            if (schema == null) {
                                throw new IllegalStateException("no schema for table " + table);
                            }
                            writer.delete(table, schema, e.key());
                            stats.dmlApplied++;
                        }
                        break;
                    default:
                        LOG.warn("sync {}: unknown binlog type {}", target.targetId(), e.type());
                        break;
                }
            }
        }
        writer.flush();
        stats.lastLsn = entries.get(entries.size() - 1).lsn();
        return stats;
    }

    @Override
    public void close() throws SQLException {
        writer.close();
    }

    /** 一次同步的统计。 */
    public static final class SyncStats {
        public int entriesRead;
        public int dmlApplied;
        public int ddlApplied;
        public long lastLsn;

        public static SyncStats empty() {
            return new SyncStats();
        }

        @Override
        public String toString() {
            return "SyncStats{entries=" + entriesRead + ", dml=" + dmlApplied
                    + ", ddl=" + ddlApplied + ", lastLsn=" + lastLsn + '}';
        }
    }
}
