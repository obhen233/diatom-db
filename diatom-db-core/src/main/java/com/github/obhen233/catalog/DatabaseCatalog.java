package com.github.obhen233.catalog;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.config.DbMode;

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
 * 库目录（P28）：维护 {@code databases.bin}（根数据目录下的库清单：库名 + 模式 + 默认引擎），
 * 并提供建删库与子目录解析。
 * <p>
 * 存储布局：{@code dbPath/<dbname>/} 子目录 = 一个命名库（库内 catalog/sequences/events 等
 * 各自独立，复用 P25.2 目录形态）；根目录为默认库（裸表名）。写入采用「临时文件 + fsync +
 * 原子 rename」（同 sequences.bin），崩溃安全。
 * <p>
 * 格式：{@code [int magic "DDB1"][int version][int count]}，
 * 每库 {@code [int nameLen][name][int modeLen][mode][int engineLen][engine]}（小端，ByteUtil）。
 * {@code mode} 为 {@code row/column/mix} 小写名；{@code engine} 可为空串 = 未指定默认引擎。
 */
public final class DatabaseCatalog {

    private static final String FILE = "databases.bin";
    private static final String TMP = "databases.bin.tmp";
    private static final int MAGIC = 0x44444231; // "DDB1"
    private static final int VERSION = 1;

    private final Path rootPath;
    private final Map<String, Database> databases; // 键小写

    public DatabaseCatalog(Path rootPath) {
        if (rootPath == null) {
            throw new IllegalArgumentException("rootPath must be non-null");
        }
        this.rootPath = rootPath;
        this.databases = new LinkedHashMap<>();
    }

    /** 从根目录加载库目录（文件不存在 = 空目录）。 */
    public static DatabaseCatalog load(Path rootPath) {
        DatabaseCatalog catalog = new DatabaseCatalog(rootPath);
        Path f = rootPath.resolve(FILE);
        if (!Files.exists(f)) {
            return catalog;
        }
        try {
            byte[] data = Files.readAllBytes(f);
            ByteBuffer buf = ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER);
            if (buf.remaining() < 12 || buf.getInt() != MAGIC || buf.getInt() != VERSION) {
                throw new IllegalStateException("corrupt database catalog: " + f);
            }
            int count = buf.getInt();
            for (int i = 0; i < count; i++) {
                String name = getString(buf);
                String mode = getString(buf);
                String engine = getString(buf);
                DbMode m = mode.isEmpty() ? null : DbMode.fromName(mode);
                catalog.databases.put(normalize(name),
                        new Database(name, m, engine.isEmpty() ? null : engine));
            }
            return catalog;
        } catch (IOException e) {
            throw new IllegalStateException("cannot read database catalog: " + f, e);
        }
    }

    /** 是否已建（忽略大小写）。 */
    public boolean exists(String name) {
        return databases.containsKey(normalize(name));
    }

    /** 取库元数据；不存在返回 null（忽略大小写）。 */
    public Database get(String name) {
        return databases.get(normalize(name));
    }

    /** 已建库名列表（按建库顺序）。 */
    public List<String> names() {
        List<String> names = new ArrayList<>();
        for (Database d : databases.values()) {
            names.add(d.name());
        }
        return names;
    }

    /** 库清单快照（建库顺序）。 */
    public List<Database> all() {
        return Collections.unmodifiableList(new ArrayList<>(databases.values()));
    }

    /** 建库（mode/engine 可为 null）；同名已存在抛 {@link IllegalArgumentException}。 */
    public synchronized Database create(String name, DbMode mode, String defaultEngine) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("database name must be non-null");
        }
        String key = normalize(name);
        if (databases.containsKey(key)) {
            throw new IllegalArgumentException("database already exists: " + name);
        }
        Database db = new Database(name, mode, defaultEngine);
        databases.put(key, db);
        save();
        return db;
    }

    /** 删库；不存在抛 {@link IllegalArgumentException}。 */
    public synchronized void drop(String name) {
        if (databases.remove(normalize(name)) == null) {
            throw new IllegalArgumentException("unknown database: " + name);
        }
        save();
    }

    /** 库的数据子目录：{@code rootPath/<dbname>}（不保证存在）。 */
    public Path subPath(String name) {
        return rootPath.resolve(name);
    }

    /** 根数据目录（默认库）。 */
    public Path rootPath() {
        return rootPath;
    }

    /** 全量持久化到 databases.bin（临时文件 + fsync + 原子 rename）。 */
    private void save() {
        try {
            Files.createDirectories(rootPath);
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
            writeInt(out, MAGIC);
            writeInt(out, VERSION);
            writeInt(out, databases.size());
            for (Database d : databases.values()) {
                writeString(out, d.name());
                writeString(out, d.mode() == null ? "" : d.mode().name().toLowerCase(Locale.ROOT));
                writeString(out, d.defaultEngine() == null ? "" : d.defaultEngine());
            }
            Path tmp = rootPath.resolve(TMP);
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ch.write(ByteBuffer.wrap(out.toByteArray()));
                ch.force(true);
            }
            Files.move(tmp, rootPath.resolve(FILE), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException("cannot persist database catalog: " + rootPath, e);
        }
    }

    private static String normalize(String s) {
        return s.toLowerCase(Locale.ROOT);
    }

    private static String getString(ByteBuffer buf) {
        int len = buf.getInt();
        if (len < 0 || buf.remaining() < len) {
            throw new IllegalStateException("corrupt database catalog");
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
