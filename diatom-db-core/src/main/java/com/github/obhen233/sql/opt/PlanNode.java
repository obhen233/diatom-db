package com.github.obhen233.sql.opt;

import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.type.Schema;

import java.util.Collections;
import java.util.List;

/**
 * 物理计划节点（P17）：优化器输出，执行器翻译为算子、{@link PlanPrinter} 渲染 EXPLAIN。
 * <p>
 * 节点类型：{@link ScanNode}（主键点查 / 全表扫描 + 下推过滤）、{@link FilterNode}（残留
 * 谓词）、{@link NestedLoopJoinNode} / {@link HashJoinNode} / {@link IndexNestedLoopJoinNode}。
 * 每个节点携带估计行数与估计代价（行处理量，long）。
 */
public abstract class PlanNode {

    /** 估计输出行数。 */
    public abstract long estRows();

    /** 估计总代价（行处理量）。 */
    public abstract long estCost();

    /** 计划树渲染（缩进文本）。 */
    public final String toStringTree() {
        StringBuilder sb = new StringBuilder();
        appendTree(sb, 0);
        return sb.toString();
    }

    protected abstract void appendTree(StringBuilder sb, int depth);

    protected static void pad(StringBuilder sb, int depth) {
        for (int i = 0; i < depth; i++) {
            sb.append("  ");
        }
    }

    // ==================== 表扫描 ====================

    /**
     * B5-1 #30：二级索引访问路径描述——非主键列等值 + 该列有二级索引时，
     * 用 {@code indexName} 索引定位 {@code column == value} 的全部行后回表。
     */
    public static final class IndexAccess {
        public final String column;    // 二级索引列名
        public final String indexName; // 二级索引名
        public final byte[] value;     // 编码后的列值（Values.encode）

        public IndexAccess(String column, String indexName, byte[] value) {
            this.column = column;
            this.indexName = indexName;
            this.value = value;
        }
    }

    /** 表扫描：主键点查（pointKey 非 null）、二级索引点查（indexAccess 非 null）或全表扫描 + 下推过滤。 */
    public static final class ScanNode extends PlanNode {
        private final String table;
        private final String alias;
        private final Schema schema;
        private final byte[] pointKey;
        private final IndexAccess indexAccess;
        private final List<Expression> filters;
        private final long rows;

        public ScanNode(String table, String alias, Schema schema, byte[] pointKey,
                        List<Expression> filters, long rows) {
            this(table, alias, schema, pointKey, null, filters, rows);
        }

        /** B5-1 #30：携带二级索引访问路径（indexAccess 非 null = 走索引点查）。 */
        public ScanNode(String table, String alias, Schema schema, byte[] pointKey,
                        IndexAccess indexAccess, List<Expression> filters, long rows) {
            this.table = table;
            this.alias = alias;
            this.schema = schema;
            this.pointKey = pointKey;
            this.indexAccess = indexAccess;
            this.filters = filters == null ? Collections.<Expression>emptyList() : filters;
            this.rows = rows;
        }

        public String table() {
            return table;
        }

        public String alias() {
            return alias;
        }

        public Schema schema() {
            return schema;
        }

        /** 主键点查字节；null = 无主键点查。 */
        public byte[] pointKey() {
            return pointKey;
        }

        /** B5-1 #30：二级索引访问路径；null = 无。 */
        public IndexAccess indexAccess() {
            return indexAccess;
        }

        /** 下推的单表过滤（点查谓词不在此列）。 */
        public List<Expression> filters() {
            return filters;
        }

        @Override
        public long estRows() {
            return rows;
        }

        @Override
        public long estCost() {
            return pointKey != null || indexAccess != null ? CostModel.pointGet() : CostModel.scan(rows);
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("Scan ").append(table);
            if (alias != null && !alias.equalsIgnoreCase(table)) {
                sb.append(" AS ").append(alias);
            }
            if (pointKey != null) {
                sb.append(" [point-lookup]");
            } else if (indexAccess != null) {
                sb.append(" [index-lookup idx=").append(indexAccess.indexName)
                        .append(" col=").append(indexAccess.column).append(']');
            }
            if (!filters.isEmpty()) {
                sb.append(" filter=");
                for (int i = 0; i < filters.size(); i++) {
                    if (i > 0) {
                        sb.append(" AND ");
                    }
                    sb.append(filters.get(i));
                }
            }
            sb.append(" estRows=").append(rows).append(" cost=").append(estCost()).append('\n');
        }
    }

    // ==================== 单行（无 FROM） ====================

    /** 单行源（P31）：{@code SELECT 1} 无 FROM 的常量投影 / 递归 CTE 锚点。 */
    public static final class SingleRowNode extends PlanNode {
        @Override
        public long estRows() {
            return 1;
        }

        @Override
        public long estCost() {
            return 1;
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("SingleRow estRows=1 cost=1\n");
        }
    }

    // ==================== 过滤 ====================

    /** 残留谓词过滤（连接后求值）。 */
    public static final class FilterNode extends PlanNode {
        private final PlanNode child;
        private final Expression predicate;

        public FilterNode(PlanNode child, Expression predicate) {
            this.child = child;
            this.predicate = predicate;
        }

        public PlanNode child() {
            return child;
        }

        public Expression predicate() {
            return predicate;
        }

        @Override
        public long estRows() {
            return Math.max(1L, (long) Math.ceil(child.estRows() * CostModel.selectivity(predicate)));
        }

        @Override
        public long estCost() {
            return child.estCost() + child.estRows();
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("Filter ").append(predicate)
                    .append(" estRows=").append(estRows()).append(" cost=").append(estCost()).append('\n');
            child.appendTree(sb, depth + 1);
        }
    }

    // ==================== 连接 ====================

    /** 连接节点基类：左（累计）+ 右（新表）+ 连接谓词（null = 交叉）。 */
    public abstract static class JoinNode extends PlanNode {
        private final PlanNode left;
        private final PlanNode right;
        private final Expression on;

        JoinNode(PlanNode left, PlanNode right, Expression on) {
            this.left = left;
            this.right = right;
            this.on = on;
        }

        public PlanNode left() {
            return left;
        }

        public PlanNode right() {
            return right;
        }

        public Expression on() {
            return on;
        }

        protected void appendJoinLine(StringBuilder sb, int depth, String kind) {
            pad(sb, depth);
            sb.append(kind);
            if (on != null) {
                sb.append(" on=").append(on);
            }
            sb.append(" estRows=").append(estRows()).append(" cost=").append(estCost()).append('\n');
            left.appendTree(sb, depth + 1);
            right.appendTree(sb, depth + 1);
        }
    }

    /** 嵌套循环连接（交叉 / 非等值；on=null 为交叉连接）。 */
    public static final class NestedLoopJoinNode extends JoinNode {
        public NestedLoopJoinNode(PlanNode left, PlanNode right, Expression on) {
            super(left, right, on);
        }

        @Override
        public long estRows() {
            return left().estRows() * right().estRows();
        }

        @Override
        public long estCost() {
            return CostModel.nestedLoopJoin(left().estRows(), right().estRows())
                    + left().estCost() + right().estCost();
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            appendJoinLine(sb, depth, "NestedLoopJoin");
        }
    }

    /** 哈希连接：等值连接；buildLeft=true 表示构建左（累计）侧、探测右侧（build 小表）。 */
    public static final class HashJoinNode extends JoinNode {
        private final boolean buildLeft;
        private final boolean viable; // #58：连接键 collation 兼容？false = 运行期回落嵌套循环

        public HashJoinNode(PlanNode left, PlanNode right, Expression on, boolean buildLeft) {
            this(left, right, on, buildLeft, true);
        }

        /** #58：{@code viable=false} 表示两侧连接键 collation 不兼容，运行期 {@code tryCreate}
         *  会返回 null 静默退化嵌套循环——EXPLAIN 据此标注，执行路径不变。 */
        public HashJoinNode(PlanNode left, PlanNode right, Expression on, boolean buildLeft, boolean viable) {
            super(left, right, on);
            this.buildLeft = buildLeft;
            this.viable = viable;
        }

        public boolean buildLeft() {
            return buildLeft;
        }

        public boolean viable() {
            return viable;
        }

        @Override
        public long estRows() {
            return left().estRows() * right().estRows();
        }

        @Override
        public long estCost() {
            long build = buildLeft ? left().estRows() : right().estRows();
            long probe = buildLeft ? right().estRows() : left().estRows();
            return CostModel.hashJoin(build, probe) + left().estCost() + right().estCost();
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("HashJoin build=").append(buildLeft ? "left" : "right");
            if (!viable) {
                sb.append(" hash→nested"); // #58：连接键 collation 不兼容，运行期静默退化嵌套循环
            }
            if (on() != null) {
                sb.append(" on=").append(on());
            }
            sb.append(" estRows=").append(estRows()).append(" cost=").append(estCost()).append('\n');
            left().appendTree(sb, depth + 1);
            right().appendTree(sb, depth + 1);
        }
    }

    /**
     * 索引嵌套循环连接：外（累计）逐行 → 内表探针——主键（{@code engine.get}，uniqueInner）或
     * 二级索引（{@code indexName} 非 null，等值区间扫描 + 回表，可多行）。
     * 内表下推过滤 {@code innerFilters} 在探针命中后逐条校验（不随右算子消费，须显式携带）。
     */
    public static final class IndexNestedLoopJoinNode extends JoinNode {
        private final String innerTable;
        private final String innerAlias;
        private final Schema innerSchema;
        private final String innerKeyColumn;
        private final String innerIndexName;   // null = 主键探针
        private final boolean uniqueInner;     // true = 每外层键至多一行（主键）
        private final List<Expression> innerFilters;

        /** right 恒为内表 ScanNode（Planner.scanNodeFor 产出），内表四元信息从其派生。 */
        public IndexNestedLoopJoinNode(PlanNode left, ScanNode right, Expression on,
                                       String innerKeyColumn, String innerIndexName,
                                       boolean uniqueInner) {
            super(left, right, on);
            this.innerTable = right.table();
            this.innerAlias = right.alias();
            this.innerSchema = right.schema();
            this.innerKeyColumn = innerKeyColumn;
            this.innerIndexName = innerIndexName;
            this.uniqueInner = uniqueInner;
            this.innerFilters = right.filters();
        }

        public String innerTable() {
            return innerTable;
        }

        public String innerAlias() {
            return innerAlias;
        }

        public Schema innerSchema() {
            return innerSchema;
        }

        public String innerKeyColumn() {
            return innerKeyColumn;
        }

        /** B5-1 #30：二级索引名；null = 主键探针。 */
        public String innerIndexName() {
            return innerIndexName;
        }

        /** B5-1 #30：true = 主键探针（每外层键至多一行）。 */
        public boolean uniqueInner() {
            return uniqueInner;
        }

        /** 内表下推过滤（探针命中后逐条校验）。 */
        public List<Expression> innerFilters() {
            return innerFilters;
        }

        @Override
        public long estRows() {
            if (uniqueInner) {
                return left().estRows(); // 每外层行至多命中一行（主键唯一）
            }
            // 二级索引：同键可多行 → 按内表过滤后行数估放大
            return Math.max(left().estRows(), left().estRows() * Math.max(1L, right().estRows()));
        }

        @Override
        public long estCost() {
            return CostModel.indexNestedLoopJoin(left().estRows(), right().estRows())
                    + left().estCost() + right().estCost();
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("IndexNLJ inner=").append(innerTable);
            if (innerAlias != null && !innerAlias.equalsIgnoreCase(innerTable)) {
                sb.append(" AS ").append(innerAlias);
            }
            sb.append(innerIndexName != null ? " key=" : " pk=").append(innerKeyColumn);
            if (innerIndexName != null) {
                sb.append(" idx=").append(innerIndexName);
            }
            if (on() != null) {
                sb.append(" on=").append(on());
            }
            sb.append(" estRows=").append(estRows()).append(" cost=").append(estCost()).append('\n');
            left().appendTree(sb, depth + 1);
            right().appendTree(sb, depth + 1);
        }
    }
}
