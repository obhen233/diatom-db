package com.github.obhen233.sql.opt;

import com.github.obhen233.engine.EngineCapability;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.exec.ExprEvaluator;
import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.Values;
import com.github.obhen233.exec.operator.HashJoinOp;
import com.github.obhen233.infoschema.InfoSchema;
import com.github.obhen233.sql.NameUtil;
import com.github.obhen233.sql.TokenType;
import com.github.obhen233.sql.ast.BinaryExpr;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.SelectStmt;
import com.github.obhen233.type.Schema;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 查询优化器（P17）：SELECT AST → 物理计划（{@link PlanNode} 树）。
 * <p>
 * 单表：主键等值点查探测 + 全量 WHERE 下推；多表：合取子句分类（单表 → 下推过滤、双表等值 →
 * 连接边、其余 → 残留谓词）、贪心小表驱动重排序、连接策略选择（主键 Index NLJ / 哈希 build
 * 小表 / 嵌套循环）。执行器把计划翻译为算子；EXPLAIN 经 {@link PlanPrinter} 渲染。
 */
public final class Planner {

    private final StorageEngine engine;
    private final EngineCapability cap;
    private final StatManager stats;
    /** P31：WITH 子句 CTE 的 Schema（表名 → Schema）；可为 null = 无 CTE。 */
    private final Map<String, Schema> cteSchemas;
    /** P28：当前库名（{@code USE} 会话态）；null/空 = 默认根库。裸表名在规划期限定为 {@code db.} 前缀。 */
    private final String currentDb;
    /** P28：信息模式注册表（可为 null = 不解析 information_schema.*）。 */
    private final InfoSchema infoSchema;
    /** B5-1 #30：是否允许二级索引访问路径。显式事务中为 false（row_disk 二级索引不经 overlay，防 read-your-writes 失真）。 */
    private final boolean allowSecondaryIndex;

    public Planner(StorageEngine engine) {
        this(engine, null);
    }

    /** P31：携带 CTE Schema 映射（递归/非递归 CTE 的表名解析回退）。 */
    public Planner(StorageEngine engine, Map<String, Schema> cteSchemas) {
        this(engine, cteSchemas, null);
    }

    /** P28：携带当前库名（Executor 按会话传入；裸表名限定为 {@code currentDb.} 前缀）。 */
    public Planner(StorageEngine engine, Map<String, Schema> cteSchemas, String currentDb) {
        this(engine, cteSchemas, currentDb, null);
    }

    /** P28 全参构造：额外携带信息模式注册表（SELECT information_schema.xxx 解析用）。 */
    public Planner(StorageEngine engine, Map<String, Schema> cteSchemas, String currentDb,
                   InfoSchema infoSchema) {
        this(engine, cteSchemas, currentDb, infoSchema, true);
    }

    /** B5-1 #30：显式事务中传入 allowSecondaryIndex=false（二级索引不经 row_disk overlay）。 */
    public Planner(StorageEngine engine, Map<String, Schema> cteSchemas, String currentDb,
                   InfoSchema infoSchema, boolean allowSecondaryIndex) {
        if (engine == null) {
            throw new IllegalArgumentException("engine must be non-null");
        }
        this.engine = engine;
        this.cteSchemas = cteSchemas;
        this.currentDb = currentDb;
        this.infoSchema = infoSchema;
        this.allowSecondaryIndex = allowSecondaryIndex;
        this.cap = EngineCapability.of(engine);
        this.stats = new StatManager(cap);
    }

    /** 优化：生成物理计划。 */
    public PlanNode plan(SelectStmt stmt) {
        if (stmt.tables().isEmpty()) {
            return new PlanNode.SingleRowNode(); // P31：无 FROM（SELECT 1）
        }
        if (stmt.isJoinQuery()) {
            return planJoin(stmt);
        }
        return planSingleTable(stmt);
    }

    // ==================== 单表 ====================

    private PlanNode planSingleTable(SelectStmt stmt) {
        SelectStmt.TableSource src = stmt.tables().get(0);
        String table = qualify(src.table());
        Schema s = requireSchema(table);
        String alias = sourceAlias(src);
        long base = rowEstimate(table);
        List<Expression> conjuncts = Rule.splitConjuncts(stmt.where());
        StatManager useStats = isInfoSchema(table) ? null : stats;
        long filtered = JoinOrder.TableInfo.estimateFiltered(base, conjuncts, table, alias, s, useStats);
        return buildScan(table, alias, s, conjuncts, base, filtered, useStats);
    }

    // ==================== 多表连接 ====================

    private PlanNode planJoin(SelectStmt stmt) {
        List<JoinOrder.TableInfo> tables = new ArrayList<>();
        for (SelectStmt.TableSource src : stmt.tables()) {
            tables.add(tableInfo(qualify(src.table()), sourceAlias(src)));
        }
        for (SelectStmt.Join j : stmt.joins()) {
            tables.add(tableInfo(qualify(j.table()), sourceAlias(j)));
        }
        // #58：别名 → TableInfo，供 HASH 策略的 EXPLAIN 退化标注（两侧 join key collation 兼容判定）
        Map<String, JoinOrder.TableInfo> byAlias = new HashMap<>();
        for (JoinOrder.TableInfo t : tables) {
            byAlias.put(t.alias.toLowerCase(Locale.ROOT), t);
        }

        List<JoinOrder.JoinEdge> edges = new ArrayList<>();
        List<Expression> residual = new ArrayList<>();
        for (SelectStmt.Join j : stmt.joins()) {
            if (j.on() != null) {
                classify(j.on(), tables, edges, residual);
            }
        }
        if (stmt.where() != null) {
            classify(stmt.where(), tables, edges, residual);
        }

        JoinOrder.OrderResult ord = JoinOrder.order(tables, edges);
        PlanNode root = scanNodeFor(ord.seed);
        Set<Expression> consumed = new HashSet<>();
        for (JoinOrder.Step step : ord.steps) {
            PlanNode.ScanNode right = scanNodeFor(step.table);
            switch (step.strategy) {
                case INDEX_NLJ:
                    // B5-1 #30：innerKeyColumn 可为主键列或二级索引列；innerIndexName 非 null = 索引探针；
                    // 内表下推过滤随右 ScanNode 派生（INDEX_NLJ 不消费右算子，须逐行校验）。
                    root = new PlanNode.IndexNestedLoopJoinNode(root, right, step.on,
                            step.innerKeyColumn, step.innerIndexName, step.uniqueInner);
                    break;
                case HASH:
                    root = new PlanNode.HashJoinNode(root, right, step.on, step.buildLeft,
                            hashJoinViable(step.on, byAlias));
                    break;
                default:
                    root = new PlanNode.NestedLoopJoinNode(root, right, step.on);
            }
            if (step.on != null) {
                consumed.add(step.on);
            }
        }
        // 未被消费为连接步谓词的双表等值边 → 回落残留过滤（防多边时谓词丢失）
        for (JoinOrder.JoinEdge e : edges) {
            if (!consumed.contains(e.predicate)) {
                residual.add(e.predicate);
            }
        }
        if (!residual.isEmpty()) {
            root = new PlanNode.FilterNode(root, combineAnd(residual));
        }
        return root;
    }

    private JoinOrder.TableInfo tableInfo(String table, String alias) {
        Schema s = requireSchema(table);
        // 信息模式表无引擎统计（路由会抛 DATABASE_NOT_FOUND）→ stats=null
        return new JoinOrder.TableInfo(table, alias, s, rowEstimate(table),
                isInfoSchema(table) ? null : stats);
    }

    /** 单表 ScanNode：下推过滤 + 主键点查探测 + B5-1 #30 二级索引点查探测。 */
    private PlanNode.ScanNode scanNodeFor(JoinOrder.TableInfo t) {
        return buildScan(t.table, t.alias, t.schema, t.filters, t.baseRows, t.filteredRows,
                isInfoSchema(t.table) ? null : stats);
    }

    /**
     * 构造 ScanNode：主键点查探测 + B5-1 #30 二级索引点查探测（非主键列等值 + 该列有二级索引），
     * 命中时从合取里只剔除产生访问路径的那个子句（其余合取仍作下推过滤）。
     * 信息模式表不经引擎路由（cap.indexNameFor 会按库打开子引擎）→ 跳过二级索引探测；
     * 对应地 stats 传 null（列统计同样不可路由）。
     */
    private PlanNode.ScanNode buildScan(String table, String alias, Schema s,
                                        List<Expression> conjuncts, long baseRows, long filteredRows,
                                        StatManager useStats) {
        int[] pointIndex = new int[1];
        byte[] pk = detectPointKey(conjuncts, s, alias, pointIndex);
        PlanNode.IndexAccess indexAccess = null;
        int skipIndex = pk != null ? pointIndex[0] : -1;
        if (pk == null && allowSecondaryIndex && !isInfoSchema(table)) {
            int[] ixIndex = new int[1];
            indexAccess = detectIndexKey(conjuncts, table, alias, s, ixIndex, cap);
            if (indexAccess != null) {
                skipIndex = ixIndex[0];
            }
        }
        List<Expression> filters = new ArrayList<>();
        for (int i = 0; i < conjuncts.size(); i++) {
            if (i != skipIndex) {
                filters.add(conjuncts.get(i));
            }
        }
        // B5-1 #31：索引点查行数——列去重值数（NDV）已知用 base/NDV（高基数列收窄更准）；
        // 未知（无统计/空索引）回退下推过滤后行数（含其它合取收缩，比硬编码 10% 更稳）。
        long rows;
        if (pk != null) {
            rows = 1;
        } else if (indexAccess != null) {
            long ndv = useStats != null ? useStats.distinctValues(table, indexAccess.column) : -1L;
            rows = ndv > 0
                    ? Math.max(1L, (long) Math.ceil((double) baseRows / ndv))
                    : filteredRows;
        } else {
            rows = filteredRows;
        }
        return new PlanNode.ScanNode(table, alias, s, pk, indexAccess, filters, rows);
    }

    /** 谓词分类：单表 → 下推；双表等值 → 连接边；其余 → 残留。 */
    private void classify(Expression predicate, List<JoinOrder.TableInfo> tables,
                          List<JoinOrder.JoinEdge> edges, List<Expression> residual) {
        for (Expression c : Rule.splitConjuncts(predicate)) {
            Set<String> refs = Rule.tableRefs(c);
            if (Rule.referencesSingleTable(c)) {
                // #59：db 限定列引用（db.t.col）→ 本地表名（t）再查 FROM 别名
                String alias = NameUtil.localName(refs.iterator().next());
                JoinOrder.TableInfo t = findTable(tables, alias);
                if (t != null) {
                    t.pushFilter(c);
                    continue;
                }
                residual.add(c); // 引用的表不在 FROM（如笔误别名）→ 残留兜底（执行期报错同现状）
                continue;
            }
            if (Rule.isEquiJoin(c)) {
                ColumnRefExpr l = (ColumnRefExpr) ((BinaryExpr) c).left();
                ColumnRefExpr r = (ColumnRefExpr) ((BinaryExpr) c).right();
                // #59：JoinEdge 表名归一化为本地表名（db 限定引用 t 属主为 db.t，alias 是本地名 t），
                // 否则 connects 永不匹配 → 等值连接退化为笛卡尔积。
                edges.add(new JoinOrder.JoinEdge(
                        NameUtil.localName(l.table()), NameUtil.localName(r.table()), c));
                continue;
            }
            residual.add(c);
        }
    }

    private static JoinOrder.TableInfo findTable(List<JoinOrder.TableInfo> tables, String alias) {
        for (JoinOrder.TableInfo t : tables) {
            if (t.alias.equalsIgnoreCase(alias)) {
                return t;
            }
        }
        return null;
    }

    /**
     * #58：等值连接能否建成哈希连接（与运行期 {@link HashJoinOp#tryCreate} 判定一致）——
     * 两侧 join key 列 collation 兼容则可行；不兼容（一侧二进制一侧 _ci，或两个不同非二进制）
     * 时运行期静默回落嵌套循环，EXPLAIN 据此标注 {@code hash→nested}。无法判定（列未解析到
     * 表）默认可行——运行期仍以 tryCreate 为最终闸门，此标注仅为 EXPLAIN 可见性。
     */
    private static boolean hashJoinViable(Expression on, Map<String, JoinOrder.TableInfo> byAlias) {
        if (!(on instanceof BinaryExpr)) {
            return false;
        }
        BinaryExpr b = (BinaryExpr) on;
        if (b.op() != TokenType.EQ) {
            return false;
        }
        if (!(b.left() instanceof ColumnRefExpr) || !(b.right() instanceof ColumnRefExpr)) {
            return false;
        }
        ColumnRefExpr l = (ColumnRefExpr) b.left();
        ColumnRefExpr r = (ColumnRefExpr) b.right();
        Schema.Column lc = columnOf(byAlias, l);
        Schema.Column rc = columnOf(byAlias, r);
        if (lc == null || rc == null) {
            return true;
        }
        return HashJoinOp.collationsCompatible(lc.collation(), rc.collation());
    }

    private static Schema.Column columnOf(Map<String, JoinOrder.TableInfo> byAlias, ColumnRefExpr ref) {
        if (ref.table() == null) {
            return null;
        }
        // #59：db 限定列引用（db.t.col）按本地表名查别名映射
        JoinOrder.TableInfo t = byAlias.get(NameUtil.localName(ref.table()).toLowerCase(Locale.ROOT));
        if (t == null) {
            return null;
        }
        int idx = t.schema.indexOf(ref.column());
        return idx < 0 ? null : t.schema.column(idx);
    }

    /** 合取列表左深 AND 折叠（空列表返回 null；供 Executor 的 DML 数据源过滤复用）。 */
    public static Expression combineAnd(List<Expression> list) {
        if (list.isEmpty()) {
            return null;
        }
        Expression cur = list.get(0);
        for (int i = 1; i < list.size(); i++) {
            cur = new BinaryExpr(TokenType.AND, cur, list.get(i));
        }
        return cur;
    }

    // ==================== 主键点查探测（下推过滤内） ====================

    /**
     * 从合取子句里找「主键 = 常量」并编码主键字节；无返回 null。常量求值失败回退扫描。
     * 点查谓词留在下推过滤里会被消费掉（scan 本身即点查）。
     * 命中时 {@code pointIndex[0]} 置为产生点查的合取下标（供调用方只剔除该子句，
     * 其余主键合取仍保留进过滤——避免 {@code WHERE pk=1 AND pk=2} 的合取被全部丢弃）。
     * <p>
     * B1-1：public 供 Executor 的 UPDATE/DELETE 复用（主键等值 WHERE 走点查，避免全表扫描）。
     */
    public static byte[] detectPointKey(List<Expression> conjuncts, Schema s, String alias, int[] pointIndex) {
        if (!s.hasPrimaryKey()) {
            return null;
        }
        for (int i = 0; i < conjuncts.size(); i++) {
            Expression c = conjuncts.get(i);
            if (!isPkConst(c, s, alias)) {
                continue;
            }
            BinaryExpr b = (BinaryExpr) c;
            Expression constExpr = b.left() instanceof ColumnRefExpr ? b.right() : b.left();
            try {
                Object v = ExprEvaluator.eval(constExpr, Tuple.EMPTY);
                if (v == null) {
                    return null;
                }
                Schema.Column pkCol = s.column(s.primaryKeyIndex());
                pointIndex[0] = i;
                return Values.encode(pkCol.type(), v, pkCol.charset());
            } catch (RuntimeException e) {
                return null;
            }
        }
        return null;
    }

    /** 子句是否为「主键 = 常量」（列引用 + 非列引用，限定表名匹配 alias，二进制排序规则）。 */
    private static boolean isPkConst(Expression c, Schema s, String alias) {
        if (!s.hasPrimaryKey()) {
            return false;
        }
        ColumnRefExpr col = Rule.eqConstColumn(c, alias);
        if (col == null) {
            return false;
        }
        Schema.Column pkCol = s.column(s.primaryKeyIndex());
        if (!col.column().equalsIgnoreCase(pkCol.name())) {
            return false;
        }
        return pkCol.collation().isBinary();
    }

    /**
     * B5-1 #30：从合取子句里找「非主键列 = 常量 + 该列有二级索引」并编码索引列值字节。
     * 返回 {@link PlanNode.IndexAccess}{column, indexName, value}；无返回 null。
     * 命中时 {@code skipIndex[0]} 置为产生该访问路径的合取下标（供调用方只剔除该子句）。
     * 常量求值失败 / 值为 NULL（NULL 等值永不真）回退扫描。public 供 Executor 的 UPDATE/DELETE 复用。
     */
    public static PlanNode.IndexAccess detectIndexKey(List<Expression> conjuncts, String table,
                                                      String alias, Schema s, int[] skipIndex,
                                                      EngineCapability cap) {
        if (cap == null || conjuncts.isEmpty()) {
            return null;
        }
        for (int i = 0; i < conjuncts.size(); i++) {
            Expression c = conjuncts.get(i);
            ColumnRefExpr col = Rule.eqConstColumn(c, alias);
            if (col == null) {
                continue;
            }
            BinaryExpr b = (BinaryExpr) c;
            Expression constExpr = b.left() == col ? b.right() : b.left();
            // 主键列已有 detectPointKey 处理（二级索引路径只走非主键列）
            String ixName = cap.indexNameFor(table, col.column());
            if (ixName == null) {
                continue;
            }
            int colIdx = s.indexOf(col.column());
            if (colIdx < 0) {
                continue;
            }
            Schema.Column ccol = s.column(colIdx);
            try {
                Object v = ExprEvaluator.eval(constExpr, Tuple.EMPTY);
                if (v == null) {
                    continue; // NULL 等值永不真，交过滤处理
                }
                byte[] value = Values.encode(ccol.type(), v, ccol.charset());
                skipIndex[0] = i;
                return new PlanNode.IndexAccess(ccol.name(), ixName, value);
            } catch (RuntimeException e) {
                return null; // 常量求值失败回退扫描
            }
        }
        return null;
    }

    private Schema requireSchema(String table) {
        // P28 信息模式：information_schema.xxx 走虚拟表注册表（不做引擎路由）
        if (infoSchema != null && NameUtil.dbOf(table) != null
                && NameUtil.dbOf(table).equalsIgnoreCase(InfoSchema.DB)) {
            return infoSchema.schema(NameUtil.localName(table));
        }
        Schema s = null;
        if (cteSchemas != null) {
            // P31 CTE / F2 派生表：优先于物理表（SQL 作用域遮蔽语义）；派生表别名被 qualify
            // 成 db. 前缀时回退本地名（别名注册在 cteSchemas）
            s = cteSchemas.get(table.toLowerCase(Locale.ROOT));
            if (s == null && NameUtil.hasDb(table)) {
                s = cteSchemas.get(NameUtil.localName(table).toLowerCase(Locale.ROOT));
            }
        }
        if (s == null) {
            s = engine.schema(table);
        }
        if (s == null) {
            throw new SqlExecException(com.github.obhen233.type.errorcode.ErrorCode.TABLE_NOT_FOUND,
                    "no such table: " + table);
        }
        return s;
    }

    /** 行数估计：信息模式表直读虚拟表行数；真实表走引擎统计（缓存）。 */
    private long rowEstimate(String table) {
        if (infoSchema != null && isInfoSchema(table)) {
            return infoSchema.estimateRows(NameUtil.localName(table));
        }
        return stats.rowCount(table);
    }

    /** 是否为信息模式表（db 前缀为 information_schema）。 */
    private boolean isInfoSchema(String table) {
        String db = NameUtil.dbOf(table);
        return db != null && db.equalsIgnoreCase(InfoSchema.DB);
    }

    // ==================== P28 多库名称解析 ====================

    /** 裸表名按当前库限定为 {@code db.} 前缀；已限定名原样返回。 */
    private String qualify(String table) {
        if (currentDb == null || currentDb.isEmpty() || NameUtil.hasDb(table)) {
            return table;
        }
        return currentDb + "." + table;
    }

    /** 表源别名：显式别名用别名；缺省用本地表名（限定名的末段）。 */
    private static String sourceAlias(SelectStmt.TableSource src) {
        String eff = src.effectiveName();
        return src.alias() == null ? NameUtil.localName(eff) : eff;
    }

    private static String sourceAlias(SelectStmt.Join j) {
        String eff = j.alias() == null ? j.table() : j.alias();
        return j.alias() == null ? NameUtil.localName(eff) : eff;
    }

    /** 供外部读取引擎（测试/工具）。 */
    public StorageEngine engine() {
        return engine;
    }
}
