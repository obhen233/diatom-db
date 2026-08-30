package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.type.Schema;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 表目录（catalog.bin）：持久化「表 → 表结构 + 二级索引定义」，供重启后重建表状态。
 * <p>
 * row_disk 中 catalog 是**权威**表定义来源（每次 DDL 立即重写）；WAL 的 DDL 记录用于
 * 恢复兜底（幂等重放）。写入采用「临时文件 + fsync + 原子 rename」，崩溃安全。
 * <p>
 * 格式：{@code [int magic "DCAT"][int version][int tableCount]}，
 * 每表 {@code [int schemaLen][schema][int indexCount]}，每索引 {@code [int nameLen][name][int colLen][column]}。
 */
final class Catalog {

    private static final String FILE = "catalog.bin";
    private static final String TMP = "catalog.bin.tmp";
    private static final int MAGIC = 0x44434154; // "DCAT"
    private static final int VERSION = 1;

    private Catalog() {
    }

    static Path file(Path dbPath) {
        return dbPath.resolve(FILE);
    }

    /**
     * 写入目录（临时文件 + fsync + 原子 rename）。
     *
     * @param defs 表名 → 表定义（schema + 索引列表）；可为空 Map（清空全部表）
     */
    static void save(Path dbPath, Map<String, TableDef> defs) throws IOException {
        Files.createDirectories(dbPath);
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        writeInt(out, MAGIC);
        writeInt(out, VERSION);
        writeInt(out, defs.size());
        for (Map.Entry<String, TableDef> e : defs.entrySet()) {
            TableDef def = e.getValue();
            byte[] schema = RowCodec.encodeSchema(def.schema);
            writeInt(out, schema.length);
            out.write(schema, 0, schema.length);
            writeInt(out, def.indexes.size());
            for (IndexDef ix : def.indexes) {
                writeString(out, ix.name());
                writeString(out, ix.column());
            }
        }
        Path tmp = dbPath.resolve(TMP);
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ch.write(ByteBuffer.wrap(out.toByteArray()));
            ch.force(true); // fsync：rename 前内容已落盘
        }
        Files.move(tmp, file(dbPath), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /**
     * 加载目录；文件缺失/损坏（magic/version 不符、越界）返回空 Map。
     */
    static Map<String, TableDef> load(Path dbPath) {
        Map<String, TableDef> defs = new HashMap<>();
        Path f = file(dbPath);
        if (!Files.exists(f)) {
            return defs;
        }
        try {
            byte[] data = Files.readAllBytes(f);
            ByteBuffer buf = ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER);
            if (buf.remaining() < 12 || buf.getInt() != MAGIC || buf.getInt() != VERSION) {
                return new HashMap<>();
            }
            int tableCount = buf.getInt();
            for (int t = 0; t < tableCount; t++) {
                int schemaLen = buf.getInt();
                if (schemaLen < 0 || buf.remaining() < schemaLen) {
                    return new HashMap<>();
                }
                byte[] schemaBytes = new byte[schemaLen];
                buf.get(schemaBytes);
                Schema schema = RowCodec.decodeSchema(schemaBytes);
                List<IndexDef> indexes = new ArrayList<>();
                int indexCount = buf.getInt();
                for (int i = 0; i < indexCount; i++) {
                    String name = getString(buf);
                    String column = getString(buf);
                    indexes.add(new IndexDef(name, column));
                }
                defs.put(schema.tableName(), new TableDef(schema, indexes));
            }
            return defs;
        } catch (IOException | RuntimeException e) {
            return new HashMap<>();
        }
    }

    /** 表定义：表结构 + 二级索引列表。 */
    static final class TableDef {
        final Schema schema;
        final List<IndexDef> indexes;

        TableDef(Schema schema, List<IndexDef> indexes) {
            this.schema = schema;
            this.indexes = indexes;
        }
    }

    // ==================== 编码 ====================

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void writeString(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeInt(out, b.length);
        out.write(b, 0, b.length);
    }

    private static String getString(ByteBuffer buf) {
        int len = buf.getInt();
        if (len < 0 || buf.remaining() < len) {
            throw new IllegalArgumentException("corrupt catalog string");
        }
        byte[] b = new byte[len];
        buf.get(b);
        return new String(b, StandardCharsets.UTF_8);
    }
}
