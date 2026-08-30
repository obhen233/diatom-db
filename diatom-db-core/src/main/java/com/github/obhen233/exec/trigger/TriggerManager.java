package com.github.obhen233.exec.trigger;

import com.github.obhen233.common.FileUtil;
import com.github.obhen233.sql.Parser;
import com.github.obhen233.sql.ast.Statement;
import com.github.obhen233.sql.ast.TriggerStmt;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * P21 触发器注册表：{@code CREATE TRIGGER} 定义的管理与持久化。
 * <p>
 * 定义持久化于 {@code <dbPath>/triggers.bin}（临时文件 + 原子 rename），每条存
 * {@link Trigger#toCreateSql()} 重建的 CREATE 语句文本；重启时经 {@link Parser#parse(String)}
 * 重新解析为 AST（SQL 文本是定义的单一事实来源）。
 * <p>
 * 与事件调度器/过程/视图同构：{@code [int magic][int version][int count][per entry
 * string name, byte timing, byte event, string table, string createSql]}，小端字节序；
 * 格式损坏/解析失败忽略对应条目。
 */
public final class TriggerManager {

    /** 触发器持久化文件名（dbPath 下）。 */
    public static final String TRIGGERS_FILE = "triggers.bin";

    private static final int MAGIC = 0x54524752; // "TGRR"
    private static final int VERSION = 1;

    private final Path file;
    private final Function<String, Statement> parseFn; // 重新解析 CREATE 文本
    private final Map<String, Trigger> triggers = new ConcurrentHashMap<>();

    /**
     * @param dbPath  数据库目录（持久化位置）；null = 无持久化（纯内存，重启即失）。
     * @param parseFn CREATE 文本 → AST（通常 {@code Parser::parse}，DIATOM 方言重解析）
     */
    public TriggerManager(Path dbPath, Function<String, Statement> parseFn) {
        this.file = dbPath == null ? null : dbPath.resolve(TRIGGERS_FILE);
        this.parseFn = parseFn != null ? parseFn : s -> Parser.parse(s);
        load();
    }

    // ==================== 管理操作（SQL CREATE/DROP TRIGGER） ====================

    /** 注册新触发器（同名已存在抛错）。 */
    public synchronized void create(TriggerStmt stmt) {
        String name = stmt.name().toLowerCase(Locale.ROOT);
        if (triggers.containsKey(name)) {
            throw new IllegalArgumentException("trigger already exists: " + name);
        }
        triggers.put(name, new Trigger(stmt));
        persist();
    }

    /** 删除触发器（不存在抛错）。 */
    public synchronized void drop(String name) {
        String key = name.toLowerCase(Locale.ROOT);
        if (triggers.remove(key) == null) {
            throw new IllegalArgumentException("no such trigger: " + key);
        }
        persist();
    }

    /** 是否存在。 */
    public boolean exists(String name) {
        return triggers.containsKey(name.toLowerCase(Locale.ROOT));
    }

    /** 查某表某时机某事件的全部触发器（按名排序，顺序确定）。 */
    public List<Trigger> lookup(String table, TriggerStmt.Timing timing, TriggerStmt.Event event) {
        List<Trigger> out = new ArrayList<>();
        for (Trigger t : triggers.values()) {
            if (t.timing() == timing && t.event() == event
                    && t.table().equalsIgnoreCase(table)) {
                out.add(t);
            }
        }
        Collections.sort(out, (a, b) -> a.name().compareTo(b.name()));
        return out;
    }

    /** 全部触发器名（已排序，测试/管理钩子）。 */
    public List<String> names() {
        List<String> names = new ArrayList<>(triggers.keySet());
        Collections.sort(names);
        return names;
    }

    /** 全部触发器定义（按名排序；P34 information_schema.triggers 数据源）。 */
    public List<Trigger> definitions() {
        List<Trigger> out = new ArrayList<>(triggers.values());
        Collections.sort(out, (a, b) -> a.name().compareTo(b.name()));
        return out;
    }

    /** 清除全部定义（引擎关闭/测试重置）。 */
    public synchronized void clear() {
        triggers.clear();
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                throw new UncheckedIOException("failed to delete " + file, e);
            }
        }
    }

    // ==================== 持久化（triggers.bin） ====================

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            byte[] data = Files.readAllBytes(file);
            ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            if (buf.getInt() != MAGIC || buf.getInt() != VERSION) {
                return;
            }
            int count = buf.getInt();
            for (int i = 0; i < count; i++) {
                String name = readString(buf);
                int timingOrd = buf.get();
                int eventOrd = buf.get();
                String table = readString(buf);
                String createSql = readString(buf);
                TriggerStmt.Timing timing = timingOrd < TriggerStmt.Timing.values().length
                        ? TriggerStmt.Timing.values()[timingOrd] : null;
                TriggerStmt.Event event = eventOrd < TriggerStmt.Event.values().length
                        ? TriggerStmt.Event.values()[eventOrd] : null;
                if (timing == null || event == null) {
                    continue;
                }
                try {
                    Statement stmt = parseFn.apply(createSql);
                    if (stmt instanceof TriggerStmt && ((TriggerStmt) stmt).body() != null) {
                        triggers.put(name, new Trigger((TriggerStmt) stmt));
                    }
                } catch (RuntimeException e) {
                    // 解析失败（语法不兼容/版本升级）：忽略该条目，不阻塞启动
                    System.err.println("[diatom-trigger] failed to re-parse trigger " + name + ": " + e.getMessage());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("failed to load triggers: " + file, e);
        } catch (RuntimeException e) {
            // 格式损坏/版本不符：忽略陈旧文件（不阻塞启动）
            triggers.clear();
        }
    }

    /** 原子重写 triggers.bin（临时文件 + rename）。 */
    private void persist() {
        if (file == null) {
            return;
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            writeInt(out, MAGIC);
            writeInt(out, VERSION);
            List<String> names = new ArrayList<>(triggers.keySet());
            Collections.sort(names);
            writeInt(out, names.size());
            for (String n : names) {
                Trigger t = triggers.get(n);
                writeString(out, t.name());
                out.write(t.timing().ordinal());
                out.write(t.event().ordinal());
                writeString(out, t.table());
                writeString(out, t.toCreateSql());
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, out.toByteArray());
            FileUtil.atomicMove(tmp, file);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to persist triggers: " + file, e);
        }
    }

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

    private static String readString(ByteBuffer buf) {
        int len = buf.getInt();
        byte[] b = new byte[len];
        buf.get(b);
        return new String(b, StandardCharsets.UTF_8);
    }
}
