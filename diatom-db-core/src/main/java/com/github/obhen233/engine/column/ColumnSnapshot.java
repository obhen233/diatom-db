package com.github.obhen233.engine.column;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.FileUtil;
import com.github.obhen233.engine.row.RowCodec;
import com.github.obhen233.type.Schema;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * per-table 列存全量快照（P25 表级懒加载）：每个表一个文件 {@code snapshots/<table>.csnap}，
 * 临时文件 + 原子 rename 落盘。快照记录各表基数组（列优先）+ 存活掩码 + 表结构 + LSN 水位，
 * 供某表首次访问时按表懒加载。
 * <p>
 * 文件格式（小端）：
 * <pre>
 * [int magic "CSNP"][int version=2][int schemaLen][schema bytes][long snapshotLsn]
 *   [int colCount][每列 ColumnArray 字节][int aliveLen][alive bytes]
 * </pre>
 * pkIndex 不落盘，恢复时由主键列 + 存活掩码重建（{@link ColumnTable#rebuildPkIndex}）。
 * magic 不符或文件缺失视为无快照（返回 null）。
 */
public final class ColumnSnapshot {

    /** 快照目录名（dbPath 下）。 */
    static final String SNAPSHOT_DIR = "snapshots";
    /** 单表快照后缀。 */
    private static final String SUFFIX = ".csnap";

    private static final int MAGIC = 0x43534E50; // "CSNP"
    private static final int VERSION = 2;

    private ColumnSnapshot() {
    }

    public static Path snapshotDir(Path dbPath) {
        return dbPath.resolve(SNAPSHOT_DIR);
    }

    /** 快照目录（兼容旧测试语义：目录存在与否 = 是否拍过快照）。 */
    public static Path snapshotFile(Path dbPath) {
        return snapshotDir(dbPath);
    }

    public static Path snapshotFile(Path dbPath, String table) {
        return snapshotDir(dbPath).resolve(table + SUFFIX);
    }

    public static Path tmpFile(Path dbPath, String table) {
        return snapshotDir(dbPath).resolve(table + SUFFIX + ".tmp");
    }

    /** 保存单表快照（调用方须先 {@code mergeDelta}，保证快照含全部数据）。 */
    public static void save(Path dbPath, String table, ColumnTable t, long snapshotLsn) throws IOException {
        FileUtil.ensureDir(snapshotDir(dbPath));
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        putInt(out, MAGIC);
        putInt(out, VERSION);
        byte[] schemaBytes = RowCodec.encodeSchema(t.schema);
        putInt(out, schemaBytes.length);
        out.write(schemaBytes, 0, schemaBytes.length);
        putLong(out, snapshotLsn);
        putInt(out, t.columns.length);
        for (ColumnArray col : t.columns) {
            byte[] colBytes = col.serialize();
            putInt(out, colBytes.length);
            out.write(colBytes, 0, colBytes.length);
        }
        putInt(out, t.alive.length);
        for (boolean b : t.alive) {
            out.write(b ? 1 : 0);
        }
        Path tmp = tmpFile(dbPath, table);
        Files.write(tmp, out.toByteArray());
        FileUtil.force(tmp); // 写前 fsync：rename 后内容已落盘，AOF 截断才不丢数据（#20）
        FileUtil.atomicMove(tmp, snapshotFile(dbPath, table));
    }

    /** 加载单表快照；无文件或格式不符返回 null。 */
    static TableData loadTable(Path dbPath, String table) throws IOException {
        Path file = snapshotFile(dbPath, table);
        if (!Files.exists(file)) {
            return null;
        }
        byte[] data = Files.readAllBytes(file);
        if (data.length < 20) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER);
        if (buf.getInt() != MAGIC || buf.getInt() != VERSION) {
            return null;
        }
        int schemaLen = buf.getInt();
        byte[] schemaBytes = new byte[schemaLen];
        buf.get(schemaBytes);
        Schema schema = RowCodec.decodeSchema(schemaBytes);
        long snapshotLsn = buf.getLong();
        ColumnTable t = new ColumnTable(schema);
        int colCount = buf.getInt();
        if (colCount != t.columns.length) {
            throw new IOException("snapshot column count mismatch for " + schema.tableName());
        }
        for (int c = 0; c < colCount; c++) {
            int colLen = buf.getInt();
            byte[] colBytes = new byte[colLen];
            buf.get(colBytes);
            t.columns[c] = ColumnArray.deserialize(ByteBuffer.wrap(colBytes).order(ByteUtil.DEFAULT_ORDER));
        }
        int aliveLen = buf.getInt();
        boolean[] alive = new boolean[aliveLen];
        for (int j = 0; j < aliveLen; j++) {
            alive[j] = buf.get() != 0;
        }
        t.alive = alive;
        t.rebuildPkIndex();
        return new TableData(schema, snapshotLsn, t);
    }

    /** 单表快照载荷。 */
    static final class TableData {
        final Schema schema;
        final long snapshotLsn;
        final ColumnTable table;

        TableData(Schema schema, long snapshotLsn, ColumnTable table) {
            this.schema = schema;
            this.snapshotLsn = snapshotLsn;
            this.table = table;
        }
    }

    // ==================== 小端编码器 ====================

    private static void putInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void putLong(ByteArrayOutputStream out, long v) {
        for (int i = 0; i < 8; i++) {
            out.write((int) ((v >>> (8 * i)) & 0xFF));
        }
    }
}
