package com.github.obhen233.engine.column;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.FileUtil;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.row.RowCodec;
import com.github.obhen233.type.Schema;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * col_disk 目录（Manifest）：每表 schema + 活动块清单 + 已删除主键集 + 检查点 LSN。
 * <p>
 * DDL/checkpoint 以「临时文件 + fsync + 原子 rename」重写（崩溃任一点重开一致）。
 * 块文件为不可变 {@code blocks/<blockId>.blk}；目录只记录块元信息（id/rowCount/pk 范围）。
 * 文件格式：
 * <pre>
 * [int magic "CDKC"][int version=1][long checkpointLsn][long nextBlockId][int tableCount]
 *  每表：[int schemaLen][schema bytes][int blockCount][每块 [long id][int rowCount][pkMin field][pkMax field]]
 *        [int deletedCount][每删除 [pk field]]
 * </pre>
 */
final class ColumnCatalog {

    static final String CATALOG_FILE = "col-disk-catalog.bin";
    static final String CATALOG_TMP = CATALOG_FILE + ".tmp";

    static final int MAGIC = 0x43444B43; // "CDKC"
    static final int VERSION = 1;

    private ColumnCatalog() {
    }

    static Path catalogFile(Path dbPath) {
        return dbPath.resolve(CATALOG_FILE);
    }

    static Path blocksDir(Path dbPath) {
        return dbPath.resolve("blocks");
    }

    static Path blockFile(Path dbPath, long blockId) {
        return blocksDir(dbPath).resolve(String.format("%08d.blk", blockId));
    }

    /** 保存目录（原子重写）。 */
    static void save(Path dbPath, Map<String, TableMeta> tables, long checkpointLsn, long nextBlockId)
            throws IOException {
        FileUtil.ensureDir(dbPath);
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        putInt(out, MAGIC);
        putInt(out, VERSION);
        putLong(out, checkpointLsn);
        putLong(out, nextBlockId);
        putInt(out, tables.size());
        for (TableMeta m : tables.values()) {
            byte[] schemaBytes = RowCodec.encodeSchema(m.schema);
            putInt(out, schemaBytes.length);
            out.write(schemaBytes, 0, schemaBytes.length);
            putInt(out, m.blocks.size());
            for (BlockMeta b : m.blocks) {
                putLong(out, b.blockId);
                putInt(out, b.rowCount);
                putField(out, b.pkMin);
                putField(out, b.pkMax);
            }
            putInt(out, m.deletedPks.size());
            for (PK pk : m.deletedPks) {
                putField(out, pk.bytes());
            }
        }
        Path tmp = dbPath.resolve(CATALOG_TMP);
        Files.write(tmp, out.toByteArray());
        FileUtil.force(tmp); // 写前 fsync：目录原子替换前已落盘（#20）
        FileUtil.atomicMove(tmp, catalogFile(dbPath));
    }

    /** 加载目录；无目录或格式不符返回 null（视为空库）。 */
    static Data load(Path dbPath) throws IOException {
        Path file = catalogFile(dbPath);
        if (!Files.exists(file)) {
            return null;
        }
        byte[] data = Files.readAllBytes(file);
        if (data.length < 28) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER);
        if (buf.getInt() != MAGIC || buf.getInt() != VERSION) {
            return null;
        }
        long checkpointLsn = buf.getLong();
        long nextBlockId = buf.getLong();
        int tableCount = buf.getInt();
        Map<String, TableMeta> tables = new HashMap<>();
        for (int i = 0; i < tableCount; i++) {
            int schemaLen = buf.getInt();
            byte[] schemaBytes = new byte[schemaLen];
            buf.get(schemaBytes);
            Schema schema = RowCodec.decodeSchema(schemaBytes);
            TableMeta m = new TableMeta(schema);
            int blockCount = buf.getInt();
            for (int j = 0; j < blockCount; j++) {
                long id = buf.getLong();
                int rc = buf.getInt();
                byte[] pkMin = getField(buf);
                byte[] pkMax = getField(buf);
                m.blocks.add(new BlockMeta(id, rc, pkMin, pkMax));
            }
            int deletedCount = buf.getInt();
            for (int j = 0; j < deletedCount; j++) {
                m.deletedPks.add(new PK(getField(buf)));
            }
            tables.put(schema.tableName().toLowerCase(Locale.ROOT), m);
        }
        return new Data(checkpointLsn, nextBlockId, tables);
    }

    /** 表目录元数据。 */
    static final class TableMeta {
        final Schema schema;
        final List<BlockMeta> blocks = new ArrayList<>();
        final Set<PK> deletedPks = new HashSet<>();

        TableMeta(Schema schema) {
            this.schema = schema;
        }
    }

    /** 块元信息。 */
    static final class BlockMeta {
        final long blockId;
        final int rowCount;
        final byte[] pkMin;
        final byte[] pkMax;

        BlockMeta(long blockId, int rowCount, byte[] pkMin, byte[] pkMax) {
            this.blockId = blockId;
            this.rowCount = rowCount;
            this.pkMin = pkMin;
            this.pkMax = pkMax;
        }
    }

    /** 目录载荷。 */
    static final class Data {
        final long checkpointLsn;
        final long nextBlockId;
        final Map<String, TableMeta> tables;

        Data(long checkpointLsn, long nextBlockId, Map<String, TableMeta> tables) {
            this.checkpointLsn = checkpointLsn;
            this.nextBlockId = nextBlockId;
            this.tables = tables;
        }
    }

    // ==================== 底层 ====================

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

    private static void putField(ByteArrayOutputStream out, byte[] data) {
        if (data == null) {
            putInt(out, -1);
            return;
        }
        putInt(out, data.length);
        out.write(data, 0, data.length);
    }

    private static byte[] getField(ByteBuffer buf) {
        int len = buf.getInt();
        if (len < 0) {
            return null;
        }
        byte[] v = new byte[len];
        buf.get(v);
        return v;
    }
}
