package com.github.obhen233.shard;

import com.github.obhen233.common.ByteUtil;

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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 分片表注册表（P18-B）：持久化 {@code dbPath/shard-catalog.bin}（magic "DSHD"），
 * 记录每张分片表的 {@link ShardTableDef}。写入采用「临时文件 + fsync + 原子 rename」
 * （同 sequences.bin / databases.bin），崩溃安全。
 * <p>
 * 格式：{@code [int magic "DSHD"][int version][int count]}，
 * 每表 {@code [int nameLen][name][int keyLen][shardKey][int count]}（小端，ByteUtil）。
 */
public final class ShardCatalog {

    private static final String FILE = "shard-catalog.bin";
    private static final String TMP = "shard-catalog.bin.tmp";
    private static final int MAGIC = 0x44534844; // "DSHD"
    private static final int VERSION = 1;

    private final Path dbPath;
    private final Map<String, ShardTableDef> defs = new LinkedHashMap<>(); // 键小写

    public ShardCatalog(Path dbPath) {
        if (dbPath == null) {
            throw new IllegalArgumentException("dbPath must be non-null");
        }
        this.dbPath = dbPath;
    }

    /** 从磁盘加载分片目录（文件不存在 = 空）。 */
    public static ShardCatalog load(Path dbPath) {
        ShardCatalog c = new ShardCatalog(dbPath);
        Path f = dbPath.resolve(FILE);
        if (!Files.exists(f)) {
            return c;
        }
        try {
            byte[] data = Files.readAllBytes(f);
            ByteBuffer buf = ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER);
            if (buf.remaining() < 12 || buf.getInt() != MAGIC || buf.getInt() != VERSION) {
                throw new IllegalStateException("corrupt shard catalog: " + f);
            }
            int count = buf.getInt();
            for (int i = 0; i < count; i++) {
                String table = getString(buf);
                String shardKey = getString(buf);
                int n = buf.getInt();
                c.defs.put(normalize(table), new ShardTableDef(table, shardKey, n));
            }
            return c;
        } catch (IOException e) {
            throw new IllegalStateException("cannot read shard catalog: " + f, e);
        }
    }

    /** 登记分片表并持久化。 */
    public synchronized void put(String table, String shardKey, int count) {
        String key = normalize(table);
        if (defs.containsKey(key)) {
            throw new IllegalArgumentException("already a sharded table: " + table);
        }
        defs.put(key, new ShardTableDef(table, shardKey, count));
        save();
    }

    /** 移除分片登记并持久化（DROP TABLE）。 */
    public synchronized void remove(String table) {
        if (defs.remove(normalize(table)) != null) {
            save();
        }
    }

    /** 表定义；非分片表/不存在返回 null。 */
    public ShardTableDef get(String table) {
        return defs.get(normalize(table));
    }

    /** 是否分片表。 */
    public boolean isSharded(String table) {
        return defs.containsKey(normalize(table));
    }

    /** 全部分片表定义（登记顺序）。 */
    public List<ShardTableDef> all() {
        return Collections.unmodifiableList(new ArrayList<>(defs.values()));
    }

    /** 全量重写目录文件。 */
    private void save() {
        try {
            Files.createDirectories(dbPath);
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
            writeInt(out, MAGIC);
            writeInt(out, VERSION);
            writeInt(out, defs.size());
            for (ShardTableDef d : defs.values()) {
                writeString(out, d.table());
                writeString(out, d.shardKey());
                writeInt(out, d.count());
            }
            Path tmp = dbPath.resolve(TMP);
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ch.write(ByteBuffer.wrap(out.toByteArray()));
                ch.force(true);
            }
            Files.move(tmp, dbPath.resolve(FILE), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException("cannot persist shard catalog: " + dbPath, e);
        }
    }

    private static String normalize(String s) {
        return s.toLowerCase(Locale.ROOT);
    }

    private static String getString(ByteBuffer buf) {
        int len = buf.getInt();
        if (len < 0 || buf.remaining() < len) {
            throw new IllegalStateException("corrupt shard catalog");
        }
        byte[] b = new byte[len];
        buf.get(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        byte[] b = ByteUtil.intToBytes(v);
        out.write(b, 0, b.length);
    }

    private static void writeString(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeInt(out, b.length);
        out.write(b, 0, b.length);
    }
}
