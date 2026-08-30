package com.github.obhen233.sql.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * SELECT 语句：{@code SELECT [DISTINCT] items FROM table[, table...] [JOIN table [ON expr]...] [WHERE expr] [ORDER BY ...] [PAGE n SIZE m]}。
 * <p>
 * FROM 支持多表：逗号连接（交叉连接）或 {@code JOIN ... ON}（P8 起）。
 * 分页：{@code PAGE n SIZE m}（n 从 0 起始，m 为页大小）；PAGE 必须搭配 SIZE。
 * 也可只写 {@code SIZE m}（此时 {@link #page()} 默认 0）。两者都不写则返回全部行
 * （{@link #size()} 为 null）。
 * <p>
 * {@code PAGE -N}：从后向前分页，取倒数第 N 页 {@code size} 行（{@link #fromEnd()} 为 true）。
 * <p>
 * 标准分页语法（#22 行偏移语义）：{@code LIMIT n} / {@code LIMIT n OFFSET m} / MySQL
 * {@code LIMIT m, n}——{@code offset} 是行偏移（跳过前 offset 行），与 {@code PAGE} 的页号
 * 语义不同（{@link #offsetBased()} 为 true，{@link #fromEnd()} 不适用）。
 */
public final class SelectStmt extends Statement {

    private final boolean distinct;
    private final List<SelectItem> items;
    private final List<TableSource> tables; // 至少一个
    private final List<Join> joins;         // JOIN 子句（可为空）
    private final Expression where;       // 可为 null
    private final List<Expression> groupBy; // #38 F1：GROUP BY 键列表（可为空）
    private final Expression having;      // #38 F1：HAVING 谓词（可为 null）
    private final List<OrderItem> orderBy; // 可为空
    private final int page;                // 0 起始；未写 PAGE 默认 0
    private final Integer size;            // 页大小；null = 不分页（返回全部）
    private final Integer offset;          // LIMIT/OFFSET 行偏移；null = 页号分页（PAGE/SIZE）

    public SelectStmt(boolean distinct, List<SelectItem> items, List<TableSource> tables,
                      List<Join> joins, Expression where, List<Expression> groupBy, Expression having,
                      List<OrderItem> orderBy, int page, Integer size, Integer offset) {
        // P31：tables 可为空（SELECT 1 无 FROM，递归 CTE 锚点 / 常量投影）
        this.distinct = distinct;
        this.items = items == null ? Collections.<SelectItem>emptyList() : items;
        this.tables = Collections.unmodifiableList(new ArrayList<>(tables));
        this.joins = joins == null ? Collections.<Join>emptyList() : Collections.unmodifiableList(new ArrayList<>(joins));
        this.where = where;
        this.groupBy = groupBy == null ? Collections.<Expression>emptyList() : groupBy;
        this.having = having;
        this.orderBy = orderBy == null ? Collections.<OrderItem>emptyList() : orderBy;
        this.page = page;
        this.size = size;
        this.offset = offset;
    }

    /** 无 GROUP BY / HAVING（旧语义）。 */
    public SelectStmt(boolean distinct, List<SelectItem> items, List<TableSource> tables,
                      List<Join> joins, Expression where, List<OrderItem> orderBy, int page, Integer size,
                      Integer offset) {
        this(distinct, items, tables, joins, where, null, null, orderBy, page, size, offset);
    }

    /** 兼容旧构造：单表。 */
    public SelectStmt(boolean distinct, List<SelectItem> items, String table,
                      Expression where, List<OrderItem> orderBy, int page, Integer size) {
        this(distinct, items, Collections.singletonList(new TableSource(table, null)),
                Collections.<Join>emptyList(), where, null, null, orderBy, page, size, null);
    }

    public boolean distinct() {
        return distinct;
    }

    public List<SelectItem> items() {
        return items;
    }

    /** 首表名（兼容单表语义；多表时取第一张表；无 FROM 返回 null）。 */
    public String table() {
        return tables.isEmpty() ? null : tables.get(0).table();
    }

    /** FROM 子句的表源列表（逗号连接的全部表）。 */
    public List<TableSource> tables() {
        return tables;
    }

    /** 显式 JOIN 子句列表。 */
    public List<Join> joins() {
        return joins;
    }

    /** 是否多表查询（逗号连接 > 1 张表或有显式 JOIN）。 */
    public boolean isJoinQuery() {
        return tables.size() > 1 || !joins.isEmpty();
    }

    /** 表源：表名 + 可选别名，或派生表（{@code (SELECT ...) AS alias}）。 */
    public static final class TableSource extends AstNode {
        private final String table;
        private final String alias;     // 可为 null（派生表必填）
        private final SelectStmt subquery; // 派生表；普通表为 null

        public TableSource(String table, String alias) {
            if (table == null) {
                throw new IllegalArgumentException("table must be non-null");
            }
            this.table = table;
            this.alias = alias;
            this.subquery = null;
        }

        /** F2 派生表：{@code (SELECT ...) [AS] alias}（别名必填）。 */
        public TableSource(SelectStmt subquery, String alias) {
            if (subquery == null || alias == null) {
                throw new IllegalArgumentException("derived table requires a subquery and alias");
            }
            this.table = null;
            this.alias = alias;
            this.subquery = subquery;
        }

        public String table() {
            return subquery == null ? table : alias;
        }

        public String alias() {
            return alias;
        }

        public boolean isSubquery() {
            return subquery != null;
        }

        public SelectStmt subquery() {
            return subquery;
        }

        /** 限定名（别名优先，缺省表名；派生表即别名）。 */
        public String effectiveName() {
            return subquery != null ? alias : (alias == null ? table : alias);
        }

        @Override
        public String toString() {
            if (subquery != null) {
                return "(" + subquery + ") AS " + alias;
            }
            return alias == null ? table : table + " AS " + alias;
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("TableSource ").append(toString()).append('\n');
            if (subquery != null) {
                subquery.appendTree(sb, depth + 1);
            }
        }
    }

    /** JOIN 子句：表 + 可选别名 + ON 条件（null = 交叉连接），或派生表 JOIN。 */
    public static final class Join extends AstNode {
        private final String table;
        private final String alias;     // 可为 null（派生表必填）
        private final Expression on;    // 可为 null（无 ON）
        private final SelectStmt subquery; // 派生表 JOIN；普通表为 null

        public Join(String table, String alias, Expression on) {
            if (table == null) {
                throw new IllegalArgumentException("table must be non-null");
            }
            this.table = table;
            this.alias = alias;
            this.on = on;
            this.subquery = null;
        }

        /** F2 派生表 JOIN：{@code JOIN (SELECT ...) AS alias [ON expr]}（别名必填）。 */
        public Join(SelectStmt subquery, String alias, Expression on) {
            if (subquery == null || alias == null) {
                throw new IllegalArgumentException("derived table join requires a subquery and alias");
            }
            this.table = null;
            this.alias = alias;
            this.on = on;
            this.subquery = subquery;
        }

        public String table() {
            return subquery == null ? table : alias;
        }

        public String alias() {
            return alias;
        }

        public boolean isSubquery() {
            return subquery != null;
        }

        public SelectStmt subquery() {
            return subquery;
        }

        public Expression on() {
            return on;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder("JOIN ");
            if (subquery != null) {
                sb.append('(').append(subquery).append(") AS ").append(alias);
            } else {
                sb.append(table);
                if (alias != null) {
                    sb.append(" AS ").append(alias);
                }
            }
            if (on != null) {
                sb.append(" ON ").append(on);
            }
            return sb.toString();
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("Join ").append(toString()).append('\n');
            if (subquery != null) {
                subquery.appendTree(sb, depth + 1);
            }
            if (on != null) {
                on.appendTree(sb, depth + 1);
            }
        }
    }

    /** 过滤条件；无 WHERE 返回 null。 */
    public Expression where() {
        return where;
    }

    /** #38 F1：GROUP BY 键列表（可为空）。 */
    public List<Expression> groupBy() {
        return groupBy;
    }

    /** #38 F1：是否有 GROUP BY 子句。 */
    public boolean hasGroupBy() {
        return !groupBy.isEmpty();
    }

    /** #38 F1：HAVING 谓词；无 HAVING 返回 null。 */
    public Expression having() {
        return having;
    }

    public List<OrderItem> orderBy() {
        return orderBy;
    }

    /** 页码（0 起始）；未写 PAGE 时为 0；负数 {@code -N} = 倒数第 N 页。 */
    public int page() {
        return page;
    }

    /** 是否从后向前分页（PAGE &lt; 0，即写了负数页码）。 */
    public boolean fromEnd() {
        return page < 0;
    }

    /** 页大小；未分页（无 PAGE/SIZE）返回 null。 */
    public Integer size() {
        return size;
    }

    /** 是否分页（写了 SIZE）。 */
    public boolean paginated() {
        return size != null;
    }

    /** 行偏移分页（LIMIT/OFFSET、LIMIT m,n）：非 null 时 {@code start = offset}（非页号）；null = PAGE/SIZE 页号分页。 */
    public Integer offset() {
        return offset;
    }

    /** 是否 LIMIT 行偏移分页（写了 LIMIT）。 */
    public boolean offsetBased() {
        return offset != null;
    }

    /** 投影项：表达式 + 可选别名。 */
    public static final class SelectItem extends AstNode {
        private final Expression expr;
        private final String alias; // 可为 null

        public SelectItem(Expression expr, String alias) {
            if (expr == null) {
                throw new IllegalArgumentException("expr must be non-null");
            }
            this.expr = expr;
            this.alias = alias;
        }

        public Expression expr() {
            return expr;
        }

        public String alias() {
            return alias;
        }

        @Override
        public String toString() {
            return alias == null ? expr.toString() : expr + " AS " + alias;
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("SelectItem");
            if (alias != null) {
                sb.append(" AS ").append(alias);
            }
            sb.append('\n');
            expr.appendTree(sb, depth + 1);
        }
    }

    /** 排序项：表达式 + 升降序。 */
    public static final class OrderItem extends AstNode {
        private final Expression expr;
        private final boolean desc;

        public OrderItem(Expression expr, boolean desc) {
            if (expr == null) {
                throw new IllegalArgumentException("expr must be non-null");
            }
            this.expr = expr;
            this.desc = desc;
        }

        public Expression expr() {
            return expr;
        }

        public boolean desc() {
            return desc;
        }

        @Override
        public String toString() {
            return expr + (desc ? " DESC" : "");
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("OrderItem").append(desc ? " DESC" : "").append('\n');
            expr.appendTree(sb, depth + 1);
        }
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("SELECT ").append(distinct ? "DISTINCT " : "")
                .append(join(items, ", "));
        if (!tables.isEmpty()) {
            sb.append(" FROM ");
            for (int i = 0; i < tables.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(tables.get(i));
            }
        }
        for (Join j : joins) {
            sb.append(' ').append(j);
        }
        if (where != null) {
            sb.append(" WHERE ").append(where);
        }
        if (!groupBy.isEmpty()) {
            sb.append(" GROUP BY ").append(join(groupBy, ", "));
        }
        if (having != null) {
            sb.append(" HAVING ").append(having);
        }
        if (!orderBy.isEmpty()) {
            sb.append(" ORDER BY ").append(join(orderBy, ", "));
        }
        if (size != null) {
            if (offset != null) {
                sb.append(" LIMIT ").append(size);
                if (offset > 0) {
                    sb.append(" OFFSET ").append(offset);
                }
            } else {
                sb.append(" PAGE ").append(page).append(" SIZE ").append(size);
            }
        }
        return sb.toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("SelectStmt[distinct=").append(distinct).append("]\n");
        appendTreeList(sb, depth, items);
        appendTreeList(sb, depth, tables);
        appendTreeList(sb, depth, joins);
        if (where != null) {
            pad(sb, depth + 1);
            sb.append("where\n");
            where.appendTree(sb, depth + 2);
        }
        if (!groupBy.isEmpty()) {
            appendTreeList(sb, depth, groupBy);
        }
        if (having != null) {
            pad(sb, depth + 1);
            sb.append("having\n");
            having.appendTree(sb, depth + 2);
        }
        if (!orderBy.isEmpty()) {
            appendTreeList(sb, depth, orderBy);
        }
        if (size != null) {
            pad(sb, depth + 1);
            if (offset != null) {
                sb.append("offset=").append(offset).append(", size=").append(size).append('\n');
            } else {
                sb.append("page=").append(page).append(", size=").append(size).append('\n');
            }
        }
    }
}
