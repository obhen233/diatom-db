package com.github.obhen233.exec.sequence;

import com.github.obhen233.engine.SequenceData;
import com.github.obhen233.engine.SequenceStore;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 序列注册表（P23）：名称 → 序列，管理显式序列（CREATE/DROP SEQUENCE）与表的隐式序列
 * （AUTO_INCREMENT 列，序列名 = 表名，同一命名空间）。
 * <p>
 * 构造时从 {@link SequenceStore} 加载持久化水位，重启后从该水位继续分配（不重复）。
 * 隐式序列元数据（自增列名）随快照持久化；{@link #reconcile} 清理崩溃遗留的孤儿隐式序列
 * （表已不存在但序列文件仍留条目）。
 */
public final class SequenceManager {

    private final SequenceStore store;
    private final Map<String, Sequence> sequences = new ConcurrentHashMap<>();
    private final Set<String> implicit = ConcurrentHashMap.newKeySet();   // 隐式序列名（=表名）
    private final Map<String, String> autoColumns = new ConcurrentHashMap<>(); // 表名 → 自增列名

    public SequenceManager(SequenceStore store) {
        if (store == null) {
            throw new IllegalArgumentException("store must be non-null");
        }
        this.store = store;
        for (SequenceData d : store.loadSequences().values()) {
            register(d);
        }
    }

    /** 创建显式序列（默认参数由调用方填好）；重名抛 IllegalArgumentException。 */
    public synchronized void create(String name, long start, long increment, long min, long max, boolean cycle) {
        String n = normalize(name);
        Sequence prev = sequences.get(n);
        if (prev != null) {
            throw new IllegalArgumentException("sequence already exists: " + name);
        }
        Sequence s = new Sequence(n, start, increment, min, max, cycle, false, null, store);
        sequences.put(n, s);
        store.persistSequence(s.snapshot(s.peekCurrent()));
    }

    /**
     * 创建表隐式序列（AUTO_INCREMENT）：序列名 = 表名。
     * 若已存在同名**隐式**序列（崩溃遗留的孤儿），覆盖重置为 start=1；同名显式序列冲突则报错。
     */
    public synchronized void createImplicit(String table, String column) {
        String n = normalize(table);
        Sequence prev = sequences.get(n);
        if (prev != null && !prev.implicit()) {
            throw new IllegalArgumentException("sequence already exists: " + table);
        }
        Sequence s = new Sequence(n, 1, 1, 1, Long.MAX_VALUE, false, true, column, store);
        sequences.put(n, s);
        implicit.add(n);
        autoColumns.put(n, column);
        store.persistSequence(s.snapshot(s.peekCurrent()));
    }

    /** 删除序列；不存在抛 IllegalArgumentException。 */
    public synchronized void drop(String name) {
        String n = normalize(name);
        if (sequences.remove(n) == null) {
            throw new IllegalArgumentException("no such sequence: " + name);
        }
        implicit.remove(n);
        autoColumns.remove(n);
        store.removeSequence(n);
    }

    /** 删除表的隐式序列（DROP TABLE 级联）；非隐式/不存在则忽略。 */
    public synchronized void dropImplicitIfExists(String table) {
        String n = normalize(table);
        if (implicit.contains(n) && sequences.remove(n) != null) {
            autoColumns.remove(n);
            store.removeSequence(n);
        }
    }

    /** 重命名表的隐式序列（RENAME TABLE 级联）；非隐式/不存在则忽略。 */
    public synchronized void renameImplicitIfExists(String oldTable, String newTable) {
        String old = normalize(oldTable);
        String neu = normalize(newTable);
        Sequence s = sequences.get(old);
        if (s == null || !s.implicit()) {
            return;
        }
        // 目标名已被任何序列占用（显式序列，或目标表自身的隐式序列）→ 不改动即抛错，
        // 避免覆盖目标隐式序列（数据丢失）；调用方负责整体回滚。
        if (sequences.containsKey(neu)) {
            throw new IllegalArgumentException("sequence already exists: " + newTable);
        }
        String column = autoColumns.get(old);
        sequences.remove(old);
        implicit.remove(old);
        autoColumns.remove(old);
        store.removeSequence(old);
        Sequence ns = new Sequence(neu, s.peekCurrent(), s.increment(), s.minValue(), s.maxValue(),
                s.cycle(), true, column, store);
        sequences.put(neu, ns);
        implicit.add(neu);
        autoColumns.put(neu, column);
        store.persistSequence(ns.snapshot(ns.peekCurrent()));
    }

    /** 重命名自增列（ALTER RENAME COLUMN）：更新隐式序列的自增列名，保留水位。 */
    public synchronized void renameImplicitColumn(String table, String newColumn) {
        String n = normalize(table);
        Sequence s = sequences.get(n);
        if (s == null || !s.implicit()) {
            throw new IllegalArgumentException("no implicit sequence for table: " + table);
        }
        autoColumns.put(n, newColumn);
        store.persistSequence(new SequenceData(s.name(), s.start(), s.increment(), s.minValue(), s.maxValue(),
                s.cycle(), s.peekCurrent(), true, newColumn));
    }

    /** 表自增列名；无隐式序列返回 null。 */
    public String autoColumn(String table) {
        return autoColumns.get(normalize(table));
    }

    /** 表是否有隐式序列。 */
    public boolean hasImplicit(String table) {
        return implicit.contains(normalize(table));
    }

    /** 全部序列（P28 信息模式 sequences 视图数据源）。 */
    public List<Sequence> all() {
        return new ArrayList<>(sequences.values());
    }

    /** 取下一个值；序列不存在抛 IllegalArgumentException。 */
    public long nextValue(String name) {
        Sequence s = sequences.get(normalize(name));
        if (s == null) {
            throw new IllegalArgumentException("no such sequence: " + name);
        }
        return s.nextValue();
    }

    /** 显式值抬升隐式序列水位（AUTO_INCREMENT 显式插入）。 */
    public void noteExplicitValue(String table, long v) {
        Sequence s = sequences.get(normalize(table));
        if (s != null) {
            s.noteExplicitValue(v);
        }
    }

    /** 清理崩溃遗留的孤儿隐式序列（对应表已不存在）。 */
    public synchronized void reconcile(Collection<String> tableNames) {
        Set<String> tables = ConcurrentHashMap.newKeySet();
        for (String t : tableNames) {
            tables.add(normalize(t));
        }
        for (String n : new java.util.HashSet<>(implicit)) {
            if (!tables.contains(n)) {
                sequences.remove(n);
                autoColumns.remove(n);
                store.removeSequence(n);
            }
        }
        implicit.retainAll(tables);
    }

    private void register(SequenceData d) {
        Sequence s = new Sequence(d, store);
        sequences.put(s.name(), s);
        if (s.implicit()) {
            implicit.add(s.name());
            if (d.column() != null && !d.column().isEmpty()) {
                autoColumns.put(s.name(), d.column());
            }
        }
    }

    private static String normalize(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }
}
