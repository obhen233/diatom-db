package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.FileUtil;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.type.Schema;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * per-table 全量快照（P25 表级懒加载）：每个表一个文件 {@code snapshots/<table>.snap}，
 * 临时文件 + 原子 rename 落盘。启动不读行数据（只读表目录拿 schema），某表首次被访问时
 * 才 {@link #loadTable} 读取该表快照 + 按 LSN 水位重放该表 AOF。
 * <p>
 * 文件格式（小端）：
 * <pre>
 * [int magic "DSNP"][int version=3][int schemaLen][schema bytes][long snapshotLsn][int rowCount]
 *   [rowCount × [int rowLen][row bytes]]
 * </pre>
 * schema 为「拍摄快照时该表的 schema」（可能早于 catalog 最新 schema——ALTER 后未再 checkpoint）；
 * 懒加载重放时由 ALTER 记录（自含 oldSchema+ops）从快照时 schema 迁移到最新。{@code snapshotLsn}
 * 为拍摄时 LSN 水位，重放跳过 {@code lsn <= watermark} 的记录（非幂等 ALTER 不二次应用）。
 * magic 不符或文件缺失视为无快照（返回 null）。
 */
public final class Snapshot {

    /** 快照目录名（dbPath 下）。 */
    public static final String SNAPSHOT_DIR = "snapshots";
    /** 单表快照后缀。 */
    private static final String SUFFIX = ".snap";

    private static final int MAGIC = 0x44534E50; // "DSNP"
    private static final int VERSION = 3;

    private Snapshot() {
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

    /** 保存单表快照（临时文件 + 原子 rename）。 */
    public static void save(Path dbPath, String table, TableState ts, long snapshotLsn) throws IOException {
        FileUtil.ensureDir(snapshotDir(dbPath));
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        putInt(out, MAGIC);
        putInt(out, VERSION);
        byte[] schemaBytes = RowCodec.encodeSchema(ts.schema);
        putInt(out, schemaBytes.length);
        out.write(schemaBytes, 0, schemaBytes.length);
        putLong(out, snapshotLsn);
        // P26 分区：跨分区收集（非分区表 = rows.values()）
        List<Row> all = ts.allRows();
        putInt(out, all.size());
        for (Row r : all) {
            byte[] rowBytes = RowCodec.encodeRow(r);
            putInt(out, rowBytes.length);
            out.write(rowBytes, 0, rowBytes.length);
        }
        Path tmp = tmpFile(dbPath, table);
        Files.write(tmp, out.toByteArray());
        FileUtil.force(tmp); // 写前 fsync：rename 后内容已落盘，AOF 截断才不丢数据（#20）
        FileUtil.atomicMove(tmp, snapshotFile(dbPath, table));
    }

    /** 加载单表快照；无文件或格式不符返回 null。 */
    public static TableData loadTable(Path dbPath, String table) throws IOException {
        Path file = snapshotFile(dbPath, table);
        if (!Files.exists(file)) {
            return null;
        }
        byte[] data = Files.readAllBytes(file);
        if (data.length < 16) {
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
        int rowCount = buf.getInt();
        Map<PK, Row> rows = new LinkedHashMap<>();
        for (int j = 0; j < rowCount; j++) {
            int rowLen = buf.getInt();
            byte[] rowBytes = new byte[rowLen];
            buf.get(rowBytes);
            Row r = RowCodec.decodeRow(rowBytes);
            rows.put(r.pk(), r);
        }
        return new TableData(schema, snapshotLsn, rows);
    }

    // ==================== 聚合 API（供测试/工具一次性读全部表） ====================

    /** 保存多表快照（每表独立文件；同一 snapshotLsn）。 */
    public static void save(Path dbPath, Map<String, TableState> tables, long snapshotLsn) throws IOException {
        for (Map.Entry<String, TableState> e : tables.entrySet()) {
            save(dbPath, e.getKey(), e.getValue(), snapshotLsn);
        }
    }

    /** 聚合加载全部表快照；快照目录不存在/空返回 null。 */
    public static Data load(Path dbPath) throws IOException {
        Path dir = snapshotDir(dbPath);
        if (!Files.isDirectory(dir)) {
            return null;
        }
        long maxLsn = 0;
        Map<String, TableState> tables = new HashMap<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*" + SUFFIX)) {
            for (Path p : stream) {
                String fileName = p.getFileName().toString();
                String table = fileName.substring(0, fileName.length() - SUFFIX.length());
                TableData td = loadTable(dbPath, table);
                if (td == null) {
                    continue;
                }
                TableState ts = new TableState(td.schema);
                // P26 分区：按主键路由入分区 map（非分区表 = rows）
                for (Row r : td.rows.values()) {
                    ts.putRow(r.pk(), r);
                }
                tables.put(table.toLowerCase(Locale.ROOT), ts);
                maxLsn = Math.max(maxLsn, td.snapshotLsn);
            }
        }
        return tables.isEmpty() ? null : new Data(0, maxLsn, tables);
    }

    /** 单表快照载荷。 */
    public static final class TableData {
        public final Schema schema;
        public final long snapshotLsn;
        public final Map<PK, Row> rows;

        TableData(Schema schema, long snapshotLsn, Map<PK, Row> rows) {
            this.schema = schema;
            this.snapshotLsn = snapshotLsn;
            this.rows = rows;
        }
    }

    /** 聚合快照载荷（P4 aofOffset 遗留恒 0）。 */
    public static final class Data {
        public final long aofOffset;
        public final long snapshotLsn;
        public final Map<String, TableState> tables;

        Data(long aofOffset, long snapshotLsn, Map<String, TableState> tables) {
            this.aofOffset = aofOffset;
            this.snapshotLsn = snapshotLsn;
            this.tables = tables;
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
