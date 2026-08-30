package com.github.obhen233.exec.view;

import com.github.obhen233.common.FileUtil;
import com.github.obhen233.exec.QueryResult;
import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.exec.cte.CteTable;
import com.github.obhen233.exec.Executor;
import com.github.obhen233.sql.Parser;
import com.github.obhen233.sql.ast.SelectStmt;
import com.github.obhen233.sql.ast.Statement;
import com.github.obhen233.sql.ast.ViewStmt;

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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * P21 视图注册表：{@code CREATE [MATERIALIZED] VIEW} 定义的管理、查询内联与持久化。
 * <p>
 * 定义持久化于 {@code <dbPath>/views.bin}（临时文件 + 原子 rename）；普通视图每条存
 * {@link View#toCreateSql()} 重建的 CREATE 语句文本，重启时经 {@link Parser#parse(String)}
 * 重新解析（SQL 文本是定义的单一事实来源）。物化视图额外存结果列名/类型与行集（类型
 * 标签编码，值规范化 Long/Double/String/byte[]/Boolean/null）。
 * <p>
 * 查询内联：{@link #inlineViews} 把 SELECT 引用到的视图（传递闭包）执行/读取为
 * {@link CteTable} 合并进 CTE 表——普通视图重新执行定义、物化视图读存储行；循环视图引用
 * 抛错。视图名与 CTE 名冲突时 CTE 优先（shadow）。
 */
public final class ViewManager {

    /** 视图持久化文件名（dbPath 下）。 */
    public static final String VIEWS_FILE = "views.bin";

    private static final int MAGIC = 0x56494557; // "VIEW"
    private static final int VERSION = 1;

    private static final int TAG_NULL = 0;
    private static final int TAG_LONG = 1;
    private static final int TAG_DOUBLE = 2;
    private static final int TAG_STRING = 3;
    private static final int TAG_BYTES = 4;
    private static final int TAG_BOOL = 5;

    private final Path file;
    private final Function<String, Statement> parseFn; // 重新解析 CREATE 文本
    private final Map<String, View> views = new ConcurrentHashMap<>();

    /**
     * @param dbPath  数据库目录（持久化位置）；null = 无持久化（纯内存，重启即失）。
     * @param parseFn CREATE 文本 → AST（通常 {@code Parser::parse}，DIATOM 方言重解析）
     */
    public ViewManager(Path dbPath, Function<String, Statement> parseFn) {
        this.file = dbPath == null ? null : dbPath.resolve(VIEWS_FILE);
        this.parseFn = parseFn != null ? parseFn : s -> Parser.parse(s);
        load();
    }

    // ==================== 管理操作（SQL CREATE/DROP VIEW / REFRESH） ====================

    /**
     * 注册视图。物化视图须传执行定义 SELECT 的结果行集；普通视图 result 传 null。
     * 同名且非 OR REPLACE 抛错。
     */
    public synchronized void create(ViewStmt stmt, QueryResult result) {
        String name = stmt.name().toLowerCase(Locale.ROOT);
        if (views.containsKey(name) && !stmt.replace()) {
            throw new IllegalArgumentException("view already exists: " + name);
        }
        View v = new View(name, stmt.materialized(), stmt.select());
        if (stmt.materialized()) {
            if (result == null) {
                throw new IllegalArgumentException("materialized view requires a result set");
            }
            v.setResult(result);
        }
        views.put(name, v);
        persist();
    }

    /** 删除视图（不存在抛错）。 */
    public synchronized void drop(String name) {
        if (views.remove(name.toLowerCase(Locale.ROOT)) == null) {
            throw new IllegalArgumentException("no such view: " + name.toLowerCase(Locale.ROOT));
        }
        persist();
    }

    /** 是否存在。 */
    public boolean exists(String name) {
        return views.containsKey(name.toLowerCase(Locale.ROOT));
    }

    /** 按名查定义；未注册返回 null。 */
    public View lookup(String name) {
        return views.get(name.toLowerCase(Locale.ROOT));
    }

    /** 全部视图名（已排序，测试/管理钩子）。 */
    public List<String> names() {
        List<String> names = new ArrayList<>(views.keySet());
        Collections.sort(names);
        return names;
    }

    /** 物化视图重执行定义并替换存储行集。 */
    public synchronized void refresh(View v, QueryResult result) {
        if (!v.materialized()) {
            throw new IllegalArgumentException("cannot refresh non-materialized view: " + v.name());
        }
        v.setResult(result);
        persist();
    }

    /** 清除全部定义（引擎关闭/测试重置）。 */
    public synchronized void clear() {
        views.clear();
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                throw new UncheckedIOException("failed to delete " + file, e);
            }
        }
    }

    // ==================== 查询内联（视图 → CTE） ====================

    /**
     * 把 stmt 引用到的全部视图（含视图定义内的嵌套视图）物化为 {@link CteTable} 并入 CTE
     * 表。普通视图重新执行定义；物化视图读存储行。返回的 map 不修改入参（复制-合并）。
     * 循环视图引用抛 {@link SqlExecException}。
     */
    public Map<String, CteTable> inlineViews(SelectStmt stmt, Map<String, CteTable> ctes, Executor executor) {
        return inlineViews(stmt, ctes, new HashSet<String>(), executor);
    }

    private Map<String, CteTable> inlineViews(SelectStmt stmt, Map<String, CteTable> ctes,
                                              Set<String> resolving, Executor executor) {
        Map<String, CteTable> merged = ctes == null ? new HashMap<String, CteTable>() : ctes;
        for (SelectStmt.TableSource src : stmt.tables()) {
            merged = materializeRef(src.table(), merged, resolving, executor);
        }
        for (SelectStmt.Join j : stmt.joins()) {
            merged = materializeRef(j.table(), merged, resolving, executor);
        }
        return merged;
    }

    private Map<String, CteTable> materializeRef(String table, Map<String, CteTable> ctes,
                                                 Set<String> resolving, Executor executor) {
        String key = table.toLowerCase(Locale.ROOT);
        if (!views.containsKey(key) || ctes.containsKey(key)) {
            return ctes; // 非视图 / CTE 名已占（shadow）/ 已物化
        }
        Map<String, CteTable> copy = new HashMap<String, CteTable>(ctes); // 复制-合并，不改调用方 map
        materialize(key, resolving, copy, executor);
        return copy;
    }

    private void materialize(String name, Set<String> resolving, Map<String, CteTable> ctes,
                             Executor executor) {
        if (ctes.containsKey(name)) {
            return;
        }
        if (!resolving.add(name)) {
            throw new SqlExecException("recursive view definition: " + name);
        }
        try {
            View v = views.get(name);
            CteTable ct;
            if (v.materialized() && v.hasRows()) {
                ct = v.toCteTable(); // 物化视图：读存储行，不重执行
            } else {
                Map<String, CteTable> nested = inlineViews(v.select(), ctes, resolving, executor);
                QueryResult r = executor.executeSelectWithCtes(v.select(), nested);
                ct = new CteTable(name, r.columns(), r.types(), r.rows());
            }
            ctes.put(name, ct);
        } finally {
            resolving.remove(name);
        }
    }

    // ==================== 持久化（views.bin） ====================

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
                byte flags = buf.get();
                boolean materialized = (flags & 1) != 0;
                String createSql = readString(buf);
                View v = null;
                try {
                    Statement stmt = parseFn.apply(createSql);
                    if (stmt instanceof ViewStmt && ((ViewStmt) stmt).select() != null) {
                        v = new View(name, materialized, ((ViewStmt) stmt).select());
                    }
                } catch (RuntimeException e) {
                    // 解析失败（语法不兼容/版本升级）：忽略该条目，不阻塞启动
                    System.err.println("[diatom-view] failed to re-parse view " + name + ": " + e.getMessage());
                }
                if (v == null) {
                    continue;
                }
                if (materialized) {
                    int colCount = buf.getInt();
                    List<String> cols = new ArrayList<>(colCount);
                    for (int k = 0; k < colCount; k++) {
                        cols.add(readString(buf));
                    }
                    int typeCount = buf.getInt();
                    List<String> types = new ArrayList<>(typeCount);
                    for (int k = 0; k < typeCount; k++) {
                        types.add(readString(buf));
                    }
                    int rowCount = buf.getInt();
                    List<Object[]> rows = new ArrayList<>(rowCount);
                    for (int k = 0; k < rowCount; k++) {
                        int valCount = buf.getInt();
                        Object[] row = new Object[valCount];
                        for (int c = 0; c < valCount; c++) {
                            row[c] = readValue(buf);
                        }
                        rows.add(row);
                    }
                    v.setResult(QueryResult.query(cols, types, rows));
                }
                views.put(name, v);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("failed to load views: " + file, e);
        } catch (RuntimeException e) {
            // 格式损坏/版本不符：忽略陈旧文件（不阻塞启动）
            views.clear();
        }
    }

    /** 原子重写 views.bin（临时文件 + rename）。 */
    private void persist() {
        if (file == null) {
            return;
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            writeInt(out, MAGIC);
            writeInt(out, VERSION);
            List<String> names = new ArrayList<>(views.keySet());
            Collections.sort(names);
            writeInt(out, names.size());
            for (String n : names) {
                View v = views.get(n);
                writeString(out, v.name());
                out.write(v.materialized() ? 1 : 0);
                writeString(out, v.toCreateSql());
                if (v.materialized()) {
                    List<String> cols = v.columnNames();
                    writeInt(out, cols.size());
                    for (String c : cols) {
                        writeString(out, c);
                    }
                    List<String> types = v.typeNames();
                    writeInt(out, types.size());
                    for (String t : types) {
                        writeString(out, t == null ? "" : t);
                    }
                    List<Object[]> rows = v.rows();
                    writeInt(out, rows.size());
                    for (Object[] row : rows) {
                        writeInt(out, row.length);
                        for (Object val : row) {
                            writeValue(out, val);
                        }
                    }
                }
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, out.toByteArray());
            FileUtil.atomicMove(tmp, file);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to persist views: " + file, e);
        }
    }

    // ==================== 值编码（物化行集） ====================

    private static void writeValue(ByteArrayOutputStream out, Object v) {
        if (v == null) {
            out.write(TAG_NULL);
        } else if (v instanceof Long) {
            out.write(TAG_LONG);
            writeLong(out, (Long) v);
        } else if (v instanceof Integer) {
            out.write(TAG_LONG);
            writeLong(out, ((Integer) v).longValue());
        } else if (v instanceof Double) {
            out.write(TAG_DOUBLE);
            writeLong(out, Double.doubleToLongBits((Double) v));
        } else if (v instanceof Float) {
            out.write(TAG_DOUBLE);
            writeLong(out, Double.doubleToLongBits(((Float) v).doubleValue()));
        } else if (v instanceof Boolean) {
            out.write(TAG_BOOL);
            out.write((Boolean) v ? 1 : 0);
        } else if (v instanceof byte[]) {
            byte[] b = (byte[]) v;
            out.write(TAG_BYTES);
            writeInt(out, b.length);
            out.write(b, 0, b.length);
        } else if (v instanceof String) {
            byte[] b = ((String) v).getBytes(StandardCharsets.UTF_8);
            out.write(TAG_STRING);
            writeInt(out, b.length);
            out.write(b, 0, b.length);
        } else {
            throw new IllegalStateException("cannot encode view row value: " + v);
        }
    }

    private static Object readValue(ByteBuffer buf) {
        switch (buf.get()) {
            case TAG_NULL:
                return null;
            case TAG_LONG:
                return buf.getLong();
            case TAG_DOUBLE:
                return Double.longBitsToDouble(buf.getLong());
            case TAG_BOOL:
                return buf.get() != 0;
            case TAG_STRING:
                return readString(buf);
            case TAG_BYTES: {
                int len = buf.getInt();
                byte[] b = new byte[len];
                buf.get(b);
                return b;
            }
            default:
                throw new IllegalArgumentException("unknown view value tag");
        }
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void writeLong(ByteArrayOutputStream out, long v) {
        for (int i = 0; i < 8; i++) {
            out.write((int) (v >>> (8 * i)) & 0xFF);
        }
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
