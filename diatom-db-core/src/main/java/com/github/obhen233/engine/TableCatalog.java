package com.github.obhen233.engine;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.FileUtil;
import com.github.obhen233.engine.row.RowCodec;
import com.github.obhen233.type.Schema;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 表目录（P25 表级懒加载）：持久化「表清单 + 每表最新 schema + LSN 高水位 maxLsn」。
 * <p>
 * 启动只读这一个文件（小）即得全部表结构，行数据按需懒加载——首次访问某表时才从该表的
 * per-table 快照 + AOF 重放。DDL（建/删/改/重命名）时原子重写（临时文件 + rename）；
 * checkpoint / close 更新 {@code maxLsn}（重启后 LSN 计数器从高水位恢复，保证新记录
 * LSN 恒高于任何快照水位，避免水位剪枝误跳新记录）。
 * <p>
 * 文件格式（小端，对齐项目字节序）。v1：
 * <pre>
 * [int magic "DCTL"][int version=1][long maxLsn][int tableCount]
 *   每表：[int nameLen][name bytes][int schemaLen][schema bytes]
 * </pre>
 * v2（P27 热冷分离）：每表末尾追加 {@code [int tierMetaLen][tierMeta bytes]}
 * （{@code tierMetaLen &lt; 0} = 无，对应 v1/热冷关闭）。load 兼容 v1。
 * <p>
 * magic 不符或文件缺失视为空库（返回空 Data）。行数据编码复用 {@link RowCodec}（schema 编码）。
 */
public final class TableCatalog {

    /** 目录文件名。 */
    public static final String CATALOG_FILE = "table-catalog.bin";

    private static final int MAGIC = 0x4443544C; // "DCTL"
    private static final int VERSION = 2;
    private static final int VERSION_1 = 1;

    private TableCatalog() {
    }

    public static Path catalogFile(Path dbPath) {
        return dbPath.resolve(CATALOG_FILE);
    }

    /** 保存目录（v2，每表无 tierMeta）；临时文件 + 原子 rename。 */
    public static void save(Path dbPath, Map<String, Schema> schemas, long maxLsn) throws IOException {
        save(dbPath, schemas, null, maxLsn);
    }

    /** 保存目录（v2，每表可选 tierMeta）；{@code tierMetas} 为 null 视作无。 */
    public static void save(Path dbPath, Map<String, Schema> schemas, Map<String, byte[]> tierMetas,
                            long maxLsn) throws IOException {
        FileUtil.ensureDir(dbPath);
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        writeInt(out, MAGIC);
        writeInt(out, VERSION);
        writeLong(out, maxLsn);
        writeInt(out, schemas.size());
        for (Map.Entry<String, Schema> e : schemas.entrySet()) {
            byte[] name = e.getKey().getBytes(StandardCharsets.UTF_8);
            writeInt(out, name.length);
            out.write(name, 0, name.length);
            byte[] schemaBytes = RowCodec.encodeSchema(e.getValue());
            writeInt(out, schemaBytes.length);
            out.write(schemaBytes, 0, schemaBytes.length);
            byte[] tier = tierMetas == null ? null : tierMetas.get(e.getKey());
            if (tier == null) {
                writeInt(out, -1);
            } else {
                writeInt(out, tier.length);
                out.write(tier, 0, tier.length);
            }
        }
        Path tmp = dbPath.resolve(CATALOG_FILE + ".tmp");
        Files.write(tmp, out.toByteArray());
        FileUtil.force(tmp); // 写前 fsync：目录原子替换前水位已落盘（#20）
        FileUtil.atomicMove(tmp, catalogFile(dbPath));
    }

    /** 单表目录条目（P27）：schema + 热冷元数据（tierMeta，可为 null）。 */
    public static final class TableMeta {
        public final Schema schema;
        public final byte[] tierMeta;

        public TableMeta(Schema schema, byte[] tierMeta) {
            this.schema = schema;
            this.tierMeta = tierMeta;
        }
    }

    /** 保存目录（v2，TableMeta 形式）；临时文件 + 原子 rename。 */
    public static void saveMetas(Path dbPath, Map<String, TableMeta> metas, long maxLsn) throws IOException {
        Map<String, Schema> schemas = new LinkedHashMap<>();
        Map<String, byte[]> tierMetas = new LinkedHashMap<>();
        for (Map.Entry<String, TableMeta> e : metas.entrySet()) {
            schemas.put(e.getKey(), e.getValue().schema);
            if (e.getValue().tierMeta != null) {
                tierMetas.put(e.getKey(), e.getValue().tierMeta);
            }
        }
        save(dbPath, schemas, tierMetas, maxLsn);
    }

    /** 加载目录；无文件/格式不符返回空 Data（视为空库）。兼容 v1/v2。 */
    public static Data load(Path dbPath) throws IOException {
        Path file = catalogFile(dbPath);
        if (!Files.exists(file)) {
            return new Data(0, Collections.emptyMap(), Collections.emptyMap());
        }
        byte[] data = Files.readAllBytes(file);
        if (data.length < 16) {
            return new Data(0, Collections.emptyMap(), Collections.emptyMap());
        }
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER);
        if (buf.getInt() != MAGIC) {
            return new Data(0, Collections.emptyMap(), Collections.emptyMap());
        }
        int version = buf.getInt();
        if (version != VERSION && version != VERSION_1) {
            return new Data(0, Collections.emptyMap(), Collections.emptyMap());
        }
        long maxLsn = buf.getLong();
        int tableCount = buf.getInt();
        Map<String, Schema> schemas = new LinkedHashMap<>();
        Map<String, byte[]> tierMetas = new LinkedHashMap<>();
        for (int i = 0; i < tableCount; i++) {
            int nameLen = buf.getInt();
            byte[] nameBytes = new byte[nameLen];
            buf.get(nameBytes);
            int schemaLen = buf.getInt();
            byte[] schemaBytes = new byte[schemaLen];
            buf.get(schemaBytes);
            String name = new String(nameBytes, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            schemas.put(name, RowCodec.decodeSchema(schemaBytes));
            if (version == VERSION && buf.remaining() >= 4) {
                int tierLen = buf.getInt();
                if (tierLen > 0 && tierLen <= buf.remaining()) {
                    byte[] tier = new byte[tierLen];
                    buf.get(tier);
                    tierMetas.put(name, tier);
                } else if (tierLen < 0) {
                    // 无 tierMeta
                } else {
                    return new Data(0, Collections.emptyMap(), Collections.emptyMap());
                }
            }
        }
        return new Data(maxLsn, schemas, tierMetas);
    }

    /** 目录载荷：maxLsn（LSN 高水位）+ 表名 → 最新 schema + 表名 → tierMeta。 */
    public static final class Data {
        public final long maxLsn;
        public final Map<String, Schema> schemas;
        /** 热冷元数据（P27，可为空表）；键为规范化表名。 */
        public final Map<String, byte[]> tierMetas;

        Data(long maxLsn, Map<String, Schema> schemas, Map<String, byte[]> tierMetas) {
            this.maxLsn = maxLsn;
            this.schemas = schemas;
            this.tierMetas = tierMetas;
        }
    }

    // ==================== 小端编码 ====================

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write(ByteUtil.intToBytes(v), 0, 4);
    }

    private static void writeLong(ByteArrayOutputStream out, long v) {
        out.write(ByteUtil.longToBytes(v), 0, 8);
    }
}
