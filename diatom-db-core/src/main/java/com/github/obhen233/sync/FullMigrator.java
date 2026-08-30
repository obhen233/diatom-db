package com.github.obhen233.sync;

import com.github.obhen233.common.FileUtil;
import com.github.obhen233.common.Log;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.type.Schema;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 全量迁移（P30 M1）：把源引擎全部表分批推送到目标库（目标 PK 幂等 upsert），
 * 迁移结束写水位 = binlog.position()，供 {@link SyncEngine} 增量续传。
 * <p>
 * 断点续传按**表粒度**：已完成表记入 {@code sync/<targetId>.progress}；重启跳过已完成表，
 * 中断表重做（目标 PK 幂等，重复写入不脏）。每表迁移完先 flush 提交再记进度。
 */
public final class FullMigrator implements AutoCloseable {

    private static final Logger LOG = Log.get(FullMigrator.class);

    private final StorageEngine source;
    private final SyncTarget target;
    private final TargetWriter writer;
    private final SyncWatermark watermark;
    private final Path progressFile;

    /**
     * @param source 源引擎（须启用 binlog）
     * @param target 目标配置
     * @param dbPath 水位/进度文件所在库目录（与源引擎同 dbPath）
     */
    public FullMigrator(StorageEngine source, SyncTarget target, Path dbPath) throws SQLException {
        if (source.binlogManager() == null) {
            throw new IllegalArgumentException(
                    "source engine " + source.engineName() + " has no binlog; full migration watermark requires it");
        }
        this.source = source;
        this.target = target;
        this.writer = new TargetWriter(target);
        this.watermark = new SyncWatermark(dbPath, target.targetId() + ".wm");
        this.progressFile = dbPath.resolve("sync").resolve(target.targetId() + ".progress");
    }

    /** 迁移全部表；返回统计。可重复调用（已完成表跳过）。 */
    public FullStats migrateAll() throws IOException, SQLException {
        Set<String> done = readProgress();
        FullStats stats = new FullStats();
        for (String table : source.tableNames()) {
            if (done.contains(table)) {
                stats.skippedTables++;
                continue;
            }
            Schema schema = source.schema(table);
            if (schema == null) {
                LOG.warn("full migrate: skip table {} (no schema)", table);
                continue;
            }
            writer.createTableIfAbsent(schema);
            try (Cursor c = source.scan(table, null)) {
                while (c.next()) {
                    writer.upsert(schema.tableName(), schema, c.row());
                    stats.rowsCopied++;
                }
            }
            writer.flush(); // 表级提交，之后才记进度
            done.add(table);
            writeProgress(done);
            stats.tablesDone++;
            LOG.debug("full migrate: table {} done ({} rows)", table, stats.rowsCopied);
        }
        // 迁移结束：写水位 = binlog.position()（SyncEngine 从此续传增量）
        long p = source.binlogManager().position();
        watermark.write(p);
        stats.watermark = p;
        LOG.info("full migrate {} done: {} tables, {} rows, watermark={}",
                target.targetId(), stats.tablesDone, stats.rowsCopied, p);
        return stats;
    }

    @Override
    public void close() throws SQLException {
        writer.close();
    }

    // ==================== 进度文件 ====================

    private Set<String> readProgress() throws IOException {
        Set<String> done = new LinkedHashSet<>();
        if (!Files.exists(progressFile)) {
            return done;
        }
        for (String line : Files.readAllLines(progressFile, StandardCharsets.UTF_8)) {
            String t = line.trim();
            if (!t.isEmpty()) {
                done.add(t);
            }
        }
        return done;
    }

    private void writeProgress(Set<String> done) throws IOException {
        FileUtil.ensureParent(progressFile);
        Path tmp = progressFile.resolveSibling(progressFile.getFileName() + ".tmp");
        StringBuilder sb = new StringBuilder();
        for (String t : done) {
            sb.append(t).append('\n');
        }
        Files.write(tmp, sb.toString().getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        FileUtil.atomicMove(tmp, progressFile);
    }

    /** 全量迁移统计。 */
    public static final class FullStats {
        public long rowsCopied;
        public int tablesDone;
        public int skippedTables;
        public long watermark;

        @Override
        public String toString() {
            return "FullStats{rows=" + rowsCopied + ", tables=" + tablesDone
                    + ", skipped=" + skippedTables + ", watermark=" + watermark + '}';
        }
    }
}
