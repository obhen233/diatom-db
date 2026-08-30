package com.github.obhen233.backup;

import com.github.obhen233.common.FileUtil;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowCodec;
import com.github.obhen233.type.Schema;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/**
 * 恢复（P20）：清空目标库 → 拷回 {@link FullBackup} 的全量数据树 → 打开引擎（数据回到
 * 全量位点）→ 依次重放 {@link IncrementalBackup} 增量段 → checkpoint 落盘。
 * <p>
 * 时间点恢复（PITR）：{@code targetLsn}（0=不限）与 {@code targetTs}（0=不限）双轨过滤——
 * 只重放 {@code lsn <= targetLsn} 且 {@code commitTs <= targetTs} 的记录；同事务记录共享
 * 同一 commitTs，按时间过滤天然保持事务原子性。
 * <p>
 * 重放走引擎公开 DML/DDL API（幂等语义：INSERT 覆盖、DELETE 仅存在时删、CREATE_TABLE
 * 仅缺失时建…），引擎自身的 WAL/AOF 同步记录重放变更——恢复后的库是**自洽的活库**，
 * 可继续读写/备份。重放产生的 binlog 是新库自己的变更流（从 0 重新编号），不代表原库位点。
 * <p>
 * 全量数据树不含 binlog/（{@link FullBackup#copyTreeExcluding} 排除），恢复后引擎 open
 * 时于目标库重建 binlog。PITR 起点早于已清理窗口时 {@link BinlogManager#readFrom} 抛
 * 明确错误——增量备份/恢复前须先确认保留策略未越过所需位点。
 */
public final class Restore {

    /** 备份元数据（backup.meta 解析结果）。 */
    public static final class Meta {
        public final String kind;
        public final long position;

        Meta(String kind, long position) {
            this.kind = kind;
            this.position = position;
        }
    }

    /** 引擎打开函数：在目标 dbPath 构造并 open 一个引擎实例。 */
    @FunctionalInterface
    public interface EngineOpener {
        StorageEngine open(Path dbPath) throws IOException;
    }

    private Restore() {
    }

    /** 解析 {@code backupDir/backup.meta}（kind/position）。 */
    public static Meta readMeta(Path backupDir) throws IOException {
        Path metaFile = backupDir.resolve("backup.meta");
        if (!Files.exists(metaFile)) {
            throw new IllegalArgumentException("not a backup dir (missing backup.meta): " + backupDir);
        }
        String kind = null;
        long position = -1;
        for (String line : Files.readAllLines(metaFile, StandardCharsets.UTF_8)) {
            if (line.startsWith("kind=")) {
                kind = line.substring("kind=".length());
            } else if (line.startsWith("position=")) {
                position = Long.parseLong(line.substring("position=".length()));
            }
        }
        if (kind == null || position < 0) {
            throw new IllegalArgumentException("invalid backup.meta: " + backupDir);
        }
        return new Meta(kind, position);
    }

    /**
     * 恢复：全量 + 增量重放。{@code targetLsn}/{@code targetTs} 为 0 表示恢复到最新
     * （不设截止）；PITR 传目标点即可。
     */
    public static void restore(Path dbPath, Path backupDir, EngineOpener opener,
                               long targetLsn, long targetTs) throws IOException {
        Meta meta = readMeta(backupDir);
        if (!"full".equals(meta.kind)) {
            throw new IllegalArgumentException("backup.meta kind=" + meta.kind + " is not a full backup");
        }
        FileUtil.ensureDir(dbPath);
        deleteContents(dbPath);
        // 全量数据树拷回（不含 binlog/）
        FullBackup.copyTreeExcluding(backupDir.resolve("data"), dbPath, "\u0000no-match\u0000");
        StorageEngine engine = opener.open(dbPath);
        try {
            List<BinlogEntry> recs = incrementalRecords(backupDir, meta.position, targetLsn, targetTs);
            for (BinlogEntry e : recs) {
                apply(engine, e);
            }
            engine.checkpoint();
        } finally {
            engine.close();
        }
    }

    /** 收集增量段中 {@code lsn > 全量位点} 且落在目标窗口内的记录（按段号升序）。 */
    static List<BinlogEntry> incrementalRecords(Path backupDir, long position,
                                                long targetLsn, long targetTs) throws IOException {
        List<BinlogEntry> out = new ArrayList<>();
        for (Path seg : IncrementalBackup.incrementalSegments(backupDir)) {
            for (BinlogEntry e : BinlogReader.readAll(seg)) {
                if (e.lsn() <= position) {
                    continue; // 全量位点之内/之前的记录已由全量数据树覆盖
                }
                if (targetLsn > 0 && e.lsn() > targetLsn) {
                    continue;
                }
                if (targetTs > 0 && e.commitTs() > targetTs) {
                    continue;
                }
                out.add(e);
            }
        }
        return out;
    }

    /**
     * 幂等变更应用器：把一条 binlog 记录作用到引擎（走公开 API，引擎同步记自身
     * WAL/AOF/binlog）。INSERT=覆盖、UPDATE=put、DELETE=仅存在时删、CREATE_TABLE=仅
     * 缺失时建（mix 按记录中的引擎名路由子引擎）、DROP/TRUNCATE/RENAME 宽容处理。
     */
    static void apply(StorageEngine engine, BinlogEntry e) throws IOException {
        switch (e.type()) {
            case INSERT: {
                engine.insert(e.table(), RowCodec.decodeRow(e.value()));
                break;
            }
            case UPDATE: {
                engine.update(e.table(), new PK(e.key()), RowCodec.decodeRow(e.value()));
                break;
            }
            case DELETE: {
                PK pk = new PK(e.key());
                if (engine.get(e.table(), pk) != null) {
                    engine.delete(e.table(), pk);
                }
                break;
            }
            case CREATE_TABLE: {
                if (engine.schema(e.table()) == null) {
                    Schema schema = RowCodec.decodeSchema(BinlogEntry.decodeSchemaFromCreateTable(e.value()));
                    String engineName = BinlogEntry.decodeEngineNameFromCreateTable(e.value());
                    if (engineName != null) {
                        engine.createTable(schema, engineName);
                    } else {
                        engine.createTable(schema);
                    }
                }
                break;
            }
            case DROP_TABLE: {
                if (engine.schema(e.table()) != null) {
                    engine.dropTable(e.table());
                }
                break;
            }
            case TRUNCATE: {
                if (engine.schema(e.table()) != null) {
                    engine.truncate(e.table());
                }
                break;
            }
            case RENAME_TABLE: {
                String newName = new String(e.value(), StandardCharsets.UTF_8);
                if (engine.schema(e.table()) != null && engine.schema(newName) == null) {
                    engine.renameTable(e.table(), newName);
                }
                break;
            }
            case ALTER_TABLE: {
                if (engine.schema(e.table()) != null) {
                    engine.alterTable(e.table(), RowCodec.decodeAlterOps(e.key()));
                }
                break;
            }
            case CREATE_INDEX: {
                String[] def = RowCodec.decodeIndexDef(e.value());
                engine.createIndex(e.table(), def[0], def[1]);
                break;
            }
            case DROP_INDEX: {
                engine.dropIndex(e.table(), new String(e.value(), StandardCharsets.UTF_8));
                break;
            }
            default:
                throw new IllegalStateException("unknown binlog type: " + e.type());
        }
    }

    /** 删除目录下全部内容（含子目录；保留目录本身）。 */
    static void deleteContents(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                if (!d.equals(dir)) {
                    Files.deleteIfExists(d);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
