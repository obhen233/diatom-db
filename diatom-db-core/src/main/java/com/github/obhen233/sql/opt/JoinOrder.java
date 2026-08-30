package com.github.obhen233.sql.opt;

import com.github.obhen233.sql.NameUtil;
import com.github.obhen233.sql.ast.BinaryExpr;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.Schema;
import com.github.obhen233.type.collation.Collation;
import com.github.obhen233.type.collation.Collations;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Join 顺序选择（P17）：贪心小表驱动 —— 每次从未连接表里选「以最小代价接入当前集合」的一张，
 * 优先走主键/二级索引（Index NLJ），其次哈希连接（build 小表），否则嵌套循环；无连接边则交叉连接。
 * <p>
 * 种子表 = 估计行数最小的表。代价模型见 {@link CostModel}（行处理量，long）。
 * <p>
 * B5-1 #30：内表连接键有二级索引时同样走 Index NLJ（{@code stats.indexNameFor} 解析索引名，
 * 索引探针可命中多行）。索引能力经 {@code StatManager} 注入（join 顺序不改变结果集）。
 */
public final class JoinOrder {

    private JoinOrder() {
    }

    /** 连接策略。 */
    public enum Strategy { NESTED_LOOP, HASH, INDEX_NLJ }

    /** 参与连接的表（含下推过滤与估计行数）。 */
    public static final class TableInfo {
        public final String table;       // 真实表名
        public final String alias;       // 限定名（effectiveName）
        public final Schema schema;
        public final List<Expression> filters = new ArrayList<>(); // 已下推的单表谓词
        public final long baseRows;      // 未过滤行数
        private final StatManager stats; // B5-1 #20 CBO：列去重值数（null = 无统计，回退默认启发）
        public long filteredRows;        // 下推过滤后估计行数

        public TableInfo(String table, String alias, Schema schema, long baseRows) {
            this(table, alias, schema, baseRows, null);
        }

        public TableInfo(String table, String alias, Schema schema, long baseRows, StatManager stats) {
            this.table = table;
            this.alias = alias;
            this.schema = schema;
            this.baseRows = baseRows;
            this.stats = stats;
            this.filteredRows = baseRows;
        }

        /** 下推一个单表谓词：加入过滤并重估行数（选择性累乘，最小 1）。 */
        public void pushFilter(Expression f) {
            filters.add(f);
            filteredRows = estimateFiltered(baseRows, filters, table, alias, schema, stats);
        }

        /** 估计过滤后行数：基数 × 各谓词选择性（EQ 列 NDV 已知 → 1/NDV，否则默认启发；ceil，最小 1）。 */
        public static long estimateFiltered(long base, List<Expression> filters,
                                            String table, String alias, Schema schema, StatManager stats) {
            if (filters.isEmpty()) {
                return base;
            }
            double sel = 1.0;
            for (Expression f : filters) {
                Long ndv = stats == null || schema == null
                        ? null : stats.ndvFor(f, table, alias, schema);
                sel *= CostModel.selectivity(f, ndv);
            }
            return Math.max(1L, (long) Math.ceil(base * sel));
        }
    }

    /** 连接边：两表间等值/关系谓词。 */
    public static final class JoinEdge {
        public final String tableA;      // effectiveName
        public final String tableB;
        public final Expression predicate;

        public JoinEdge(String tableA, String tableB, Expression predicate) {
            this.tableA = tableA;
            this.tableB = tableB;
            this.predicate = predicate;
        }
    }

    /** 一个连接步骤：本步加入的新表 + 连接谓词 + 策略。 */
    public static final class Step {
        public final TableInfo table;
        public final Expression on;         // null = 交叉
        public final Strategy strategy;
        public final boolean buildLeft;     // HASH 时有效：build 左（累计）侧
        public final String innerKeyColumn; // INDEX_NLJ 时有效：新表探测列名（主键或二级索引列）
        public final String innerIndexName; // INDEX_NLJ 时有效：二级索引名；null = 主键探针
        public final boolean uniqueInner;   // INDEX_NLJ 时有效：true = 每外层键至多一行（主键）
        final long cost;

        Step(TableInfo table, Expression on, Strategy strategy, boolean buildLeft,
             String innerKeyColumn, String innerIndexName, boolean uniqueInner, long cost) {
            this.table = table;
            this.on = on;
            this.strategy = strategy;
            this.buildLeft = buildLeft;
            this.innerKeyColumn = innerKeyColumn;
            this.innerIndexName = innerIndexName;
            this.uniqueInner = uniqueInner;
            this.cost = cost;
        }
    }

    /** 排序结果：种子表 + 后续加入步骤（顺序即连接次序）。 */
    public static final class OrderResult {
        public final TableInfo seed;
        public final List<Step> steps;

        OrderResult(TableInfo seed, List<Step> steps) {
            this.seed = seed;
            this.steps = steps;
        }
    }

    /**
     * 贪心排序：种子 = 估计行数最小的表；返回加入顺序。
     * 索引/统计能力按表取自 {@link TableInfo#stats}（null = 无二级索引与列统计，回退默认），
     * 因此信息模式表（stats=null）不会被误路由到引擎库。
     */
    public static OrderResult order(List<TableInfo> tables, List<JoinEdge> edges) {
        if (tables.isEmpty()) {
            return new OrderResult(null, Collections.<Step>emptyList());
        }
        TableInfo seed = tables.get(0);
        for (TableInfo t : tables) {
            if (t.filteredRows < seed.filteredRows) {
                seed = t;
            }
        }
        // #46：别名 → TableInfo，供 INDEX_NLJ 探针的 collation 兼容性判定（连接两侧列 schema）。
        Map<String, TableInfo> byAlias = new HashMap<>();
        for (TableInfo t : tables) {
            byAlias.put(t.alias, t);
        }
        Set<String> used = new HashSet<>();
        used.add(seed.alias);
        long accumRows = seed.filteredRows;

        List<Step> steps = new ArrayList<>();
        while (used.size() < tables.size()) {
            Step best = null;
            for (TableInfo t : tables) {
                if (used.contains(t.alias)) {
                    continue;
                }
                Step s = bestStep(t, edges, used, accumRows, byAlias);
                if (best == null || s.cost < best.cost) {
                    best = s;
                }
            }
            // 优先接入有连接边的表：交叉连接仅在无连接选项时采用，
            // 否则未消费的连接边谓词会丢失（须回落到残留过滤）。
            Step chosen = best;
            if (best != null && best.on == null) {
                Step connected = null;
                for (TableInfo t : tables) {
                    if (used.contains(t.alias)) {
                        continue;
                    }
                    Step s = bestStep(t, edges, used, accumRows, byAlias);
                    if (s.on != null && (connected == null || s.cost < connected.cost)) {
                        connected = s;
                    }
                }
                if (connected != null) {
                    chosen = connected;
                }
            }
            steps.add(chosen);
            used.add(chosen.table.alias);
            accumRows = chosen.strategy == Strategy.INDEX_NLJ
                    ? (chosen.uniqueInner ? accumRows : accumRows * Math.max(1L, chosen.table.filteredRows))
                    : accumRows * chosen.table.filteredRows;
        }
        return new OrderResult(seed, steps);
    }

    /** 候选表接入当前连接集的最优步骤；无连接边 → 交叉连接（NLJ，on=null）。 */
    private static Step bestStep(TableInfo t, List<JoinEdge> edges, Set<String> used, long accumRows,
                                 Map<String, TableInfo> byAlias) {
        Step best = null;
        for (JoinEdge e : edges) {
            if (!connects(e, t.alias, used)) {
                continue;
            }
            ProbeKey probe = tSideIndex(e, t, byAlias);
            if (probe != null) {
                Step s = new Step(t, e.predicate, Strategy.INDEX_NLJ, false,
                        probe.column, probe.indexName, probe.indexName == null,
                        CostModel.indexNestedLoopJoin(accumRows, t.filteredRows));
                if (best == null || s.cost < best.cost) {
                    best = s;
                }
            } else if (Rule.isEquiJoin(e.predicate)) {
                boolean buildLeft = accumRows < t.filteredRows;
                long cost = CostModel.hashJoin(Math.min(accumRows, t.filteredRows),
                        Math.max(accumRows, t.filteredRows));
                Step s = new Step(t, e.predicate, Strategy.HASH, buildLeft, null, null, false, cost);
                if (best == null || s.cost < best.cost) {
                    best = s;
                }
            } else {
                long cost = CostModel.nestedLoopJoin(accumRows, t.filteredRows);
                Step s = new Step(t, e.predicate, Strategy.NESTED_LOOP, false, null, null, false, cost);
                if (best == null || s.cost < best.cost) {
                    best = s;
                }
            }
        }
        if (best != null) {
            return best;
        }
        return new Step(t, null, Strategy.NESTED_LOOP, false, null, null, false,
                CostModel.nestedLoopJoin(accumRows, t.filteredRows));
    }

    /** 边是否把 t 与当前集合中的某表相连。 */
    private static boolean connects(JoinEdge e, String alias, Set<String> used) {
        boolean hasT = e.tableA.equalsIgnoreCase(alias) || e.tableB.equalsIgnoreCase(alias);
        if (!hasT) {
            return false;
        }
        String other = e.tableA.equalsIgnoreCase(alias) ? e.tableB : e.tableA;
        return used.contains(other);
    }

    /** 探针描述：连接键列 + 索引名（null = 主键探针）。 */
    private static final class ProbeKey {
        final String column;
        final String indexName; // null = 主键探针

        ProbeKey(String column, String indexName) {
            this.column = column;
            this.indexName = indexName;
        }
    }

    /**
     * 边谓词中 t 侧的列是否有可探针索引：
     * <ul>
     *   <li>主键列（二进制排序规则）→ 主键探针（indexName=null，每外层键至多一行）；</li>
     *   <li>B5-1 #30：二级索引列 → 索引探针（{@code cap.indexNameFor} 解析索引名，可多行）。</li>
     * </ul>
     * 无索引 / 非等值 / 列不在 t 上返回 null。
     */
    private static ProbeKey tSideIndex(JoinEdge e, TableInfo t, Map<String, TableInfo> byAlias) {
        Schema s = t.schema;
        if (!s.hasPrimaryKey()) {
            return null;
        }
        ColumnRefExpr ref = Rule.columnRefFor(e.predicate, t.alias);
        if (ref == null) {
            return null;
        }
        int colIdx = s.indexOf(ref.column());
        if (colIdx < 0) {
            return null;
        }
        Schema.Column c = s.column(colIdx);
        // #46：探针索引键集须是连接比较匹配集的超集，否则等值连接漏匹配
        // （如 _ci 外列 = binary 内键：探针字节相等过严）。不一致回退 HASH/NLJ（运行时 ON 复验兜底正确性）。
        if (!probeCollationCompatible(e, t, c, byAlias)) {
            return null;
        }
        // 主键列（二进制）→ 主键探针
        if (s.primaryKeyIndex() == colIdx && c.collation().isBinary()) {
            return new ProbeKey(c.name(), null);
        }
        // B5-1 #30：二级索引列 → 索引探针（t.stats 按表注入，信息模式表为 null 不路由）
        if (t.stats != null) {
            String ix = t.stats.indexNameFor(t.table, ref.column());
            if (ix != null) {
                return new ProbeKey(c.name(), ix);
            }
        }
        return null;
    }

    /**
     * #46 INDEX_NLJ collation 兼容性：探针索引键集必须是连接比较匹配集的超集。
     * 镜像 {@code ExprEvaluator.resolveComparisonCollation} 的「左列 → 右列 → 默认二进制」规则求比较 collation：
     * <ul>
     *   <li>内键二进制 + 比较二进制 → 探针 = 字节相等 = 比较，安全；比较非二进制（_ci）时探针过严 → 漏匹配；</li>
     *   <li>内键非二进制 → 须与比较 collation 同名同 charset（_ci 折叠 toUpperCase(ROOT) 一致 + 字符集一致），
     *       否则折叠/字符集差异同样可能漏匹配。</li>
     * </ul>
     */
    private static boolean probeCollationCompatible(JoinEdge e, TableInfo t, Schema.Column innerKey,
                                                    Map<String, TableInfo> byAlias) {
        Collation inner = innerKey.collation();
        Collation cmp = comparisonCollation(e, byAlias);
        if (inner.isBinary()) {
            return cmp.isBinary();
        }
        return !cmp.isBinary()
                && inner.name().equals(cmp.name())
                && inner.charset().equals(cmp.charset());
    }

    /** 连接等值比较的 collation：按 ExprEvaluator.resolveComparisonCollation 的「左列 → 右列 → 默认二进制」。 */
    private static Collation comparisonCollation(JoinEdge e, Map<String, TableInfo> byAlias) {
        if (e.predicate instanceof BinaryExpr) {
            BinaryExpr b = (BinaryExpr) e.predicate;
            if (b.left() instanceof ColumnRefExpr && b.right() instanceof ColumnRefExpr) {
                Collation c = columnCollation((ColumnRefExpr) b.left(), byAlias);
                if (c == null) {
                    c = columnCollation((ColumnRefExpr) b.right(), byAlias);
                }
                if (c != null) {
                    return c;
                }
            }
        }
        return Collations.binary(CharsetCodec.DEFAULT_CHARSET);
    }

    /** 列引用的非二进制 collation（对齐 ExprEvaluator.collationOf：binary 列返回 null）。 */
    private static Collation columnCollation(ColumnRefExpr ref, Map<String, TableInfo> byAlias) {
        TableInfo ti = byAlias.get(ref.table());
        if (ti == null) {
            ti = byAlias.get(NameUtil.localName(ref.table())); // db 限定列引用 → 本地表名
        }
        if (ti == null) {
            return null;
        }
        int idx = ti.schema.indexOf(ref.column());
        if (idx < 0) {
            return null;
        }
        Collation c = ti.schema.column(idx).collation();
        return c != null && !c.isBinary() ? c : null;
    }
}
