package com.github.obhen233.exec.proc;

import com.github.obhen233.common.FileUtil;
import com.github.obhen233.sql.Parser;
import com.github.obhen233.sql.ast.ProcedureStmt;
import com.github.obhen233.sql.ast.Statement;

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
 * P21 存储过程/存储函数注册表：{@code CREATE [PROCEDURE|FUNCTION]} 定义的管理与持久化。
 * <p>
 * 定义持久化于 {@code <dbPath>/procedures.bin}（临时文件 + 原子 rename），每条存
 * {@link Procedure#toCreateSql()} 重建的 CREATE 语句文本；重启时经 {@link Parser#parse(String)}
 * 重新解析为 AST（SQL 文本是定义的单一事实来源，AST 结构升级不破坏文件）。
 * <p>
 * 与事件调度器（events.bin）同构：{@code [int magic][int version][int count][per entry
 * string name, byte kind, string createSql]}，小端字节序；格式损坏/解析失败忽略对应条目。
 */
public final class ProcedureManager {

    /** 存储过程/函数持久化文件名（dbPath 下）。 */
    public static final String PROCEDURES_FILE = "procedures.bin";

    private static final int MAGIC = 0x50524344; // "PRCD"
    private static final int VERSION = 1;

    private final Path file;
    private final Function<String, Statement> parseFn; // 重新解析 CREATE 文本
    private final Map<String, Procedure> procedures = new ConcurrentHashMap<>();

    /**
     * @param dbPath  数据库目录（持久化位置）；null = 无持久化（纯内存，重启即失）。
     * @param parseFn CREATE 文本 → AST（通常 {@code Parser::parse}，DIATOM 方言重解析）
     */
    public ProcedureManager(Path dbPath, Function<String, Statement> parseFn) {
        this.file = dbPath == null ? null : dbPath.resolve(PROCEDURES_FILE);
        this.parseFn = parseFn != null ? parseFn : s -> Parser.parse(s);
        load();
    }

    // ==================== 管理操作（SQL CREATE/DROP PROCEDURE|FUNCTION） ====================

    /** 注册新过程/函数（同 kind+name 已存在抛错）。 */
    public synchronized void create(ProcedureStmt stmt) {
        String key = key(stmt.kind(), stmt.name());
        if (procedures.containsKey(key)) {
            throw new IllegalArgumentException(stmt.kind() + " already exists: " + stmt.name());
        }
        procedures.put(key, new Procedure(stmt));
        persist();
    }

    /** 删除过程/函数（不存在抛错）。 */
    public synchronized void drop(ProcedureStmt.Kind kind, String name) {
        if (procedures.remove(key(kind, name)) == null) {
            throw new IllegalArgumentException("no such " + kind.name().toLowerCase(Locale.ROOT) + ": " + name);
        }
        persist();
    }

    /** 是否存在。 */
    public boolean exists(ProcedureStmt.Kind kind, String name) {
        return procedures.containsKey(key(kind, name));
    }

    /** 按 kind+name 查定义；未注册返回 null。 */
    public Procedure lookup(ProcedureStmt.Kind kind, String name) {
        return procedures.get(key(kind, name));
    }

    /** 全部定义名（"kind:name" 已排序，测试/管理钩子）。 */
    public List<String> names() {
        List<String> names = new ArrayList<>(procedures.keySet());
        Collections.sort(names);
        return names;
    }

    /** 清除全部定义（引擎关闭/测试重置）。 */
    public synchronized void clear() {
        procedures.clear();
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                throw new UncheckedIOException("failed to delete " + file, e);
            }
        }
    }

    // ==================== 持久化（procedures.bin） ====================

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
                int kindOrd = buf.get();
                ProcedureStmt.Kind kind = kindOrd < ProcedureStmt.Kind.values().length
                        ? ProcedureStmt.Kind.values()[kindOrd] : null;
                String createSql = readString(buf);
                if (kind == null) {
                    continue;
                }
                try {
                    Statement stmt = parseFn.apply(createSql);
                    if (stmt instanceof ProcedureStmt) {
                        procedures.put(key(kind, name), new Procedure((ProcedureStmt) stmt));
                    }
                } catch (RuntimeException e) {
                    // 解析失败（语法不兼容/版本升级）：忽略该条目，不阻塞启动
                    System.err.println("[diatom-proc] failed to re-parse " + kind + " " + name + ": " + e.getMessage());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("failed to load procedures: " + file, e);
        } catch (RuntimeException e) {
            // 格式损坏/版本不符：忽略陈旧文件（不阻塞启动）
            procedures.clear();
        }
    }

    /** 原子重写 procedures.bin（临时文件 + rename）。 */
    private void persist() {
        if (file == null) {
            return;
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            writeInt(out, MAGIC);
            writeInt(out, VERSION);
            List<String> names = new ArrayList<>(procedures.keySet());
            Collections.sort(names);
            writeInt(out, names.size());
            for (String n : names) {
                Procedure p = procedures.get(n);
                writeString(out, p.name());
                out.write(p.kind().ordinal());
                writeString(out, p.toCreateSql());
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, out.toByteArray());
            FileUtil.atomicMove(tmp, file);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to persist procedures: " + file, e);
        }
    }

    private static String key(ProcedureStmt.Kind kind, String name) {
        return kind.name().toLowerCase(Locale.ROOT) + ":" + name.toLowerCase(Locale.ROOT);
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
