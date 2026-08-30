package com.github.obhen233.sql.ast;

import java.util.Locale;

/**
 * 视图语句（P21）：{@code CREATE [OR REPLACE] [MATERIALIZED] VIEW name AS SELECT ...} /
 * {@code DROP VIEW name} / {@code REFRESH MATERIALIZED VIEW name}。
 * <p>
 * 普通视图为定义内联（查询时展开 SELECT 为临时 CTE）；物化视图在建/刷新时执行 SELECT
 * 并把结果行集持久化（查询读存储行，REFRESH 重执行）。可更新视图（单表列投影）支持
 * INSERT/UPDATE/DELETE 重写到底层表。
 */
public final class ViewStmt extends Statement {

    /** 操作。 */
    public enum Action { CREATE, DROP, REFRESH }

    private final Action action;
    private final String name;
    private final boolean replace;      // CREATE OR REPLACE
    private final boolean materialized; // CREATE MATERIALIZED VIEW
    private final SelectStmt select;    // CREATE 的视图定义；DROP/REFRESH null

    /** CREATE [OR REPLACE] [MATERIALIZED] VIEW。 */
    public ViewStmt(Action action, String name, boolean replace, boolean materialized, SelectStmt select) {
        if (action == null || name == null) {
            throw new IllegalArgumentException("action/name must be non-null");
        }
        this.action = action;
        this.name = name.toLowerCase(Locale.ROOT);
        this.replace = replace;
        this.materialized = materialized;
        this.select = select;
    }

    /** DROP / REFRESH：action + name。 */
    public ViewStmt(Action action, String name) {
        this(action, name, false, false, null);
    }

    public Action action() {
        return action;
    }

    /** 视图名（规范化小写）。 */
    public String name() {
        return name;
    }

    public boolean replace() {
        return replace;
    }

    public boolean materialized() {
        return materialized;
    }

    /** CREATE 的视图定义 SELECT；DROP/REFRESH null。 */
    public SelectStmt select() {
        return select;
    }

    @Override
    public String toString() {
        switch (action) {
            case CREATE:
                return "CREATE " + (replace ? "OR REPLACE " : "")
                        + (materialized ? "MATERIALIZED " : "") + "VIEW " + name + " AS " + select;
            case DROP:
                return "DROP VIEW " + name;
            case REFRESH:
                return "REFRESH MATERIALIZED VIEW " + name;
            default:
                return action.name() + " VIEW " + name;
        }
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("ViewStmt[action=").append(action).append(", name=").append(name)
                .append(replace ? ", replace" : "")
                .append(materialized ? ", materialized" : "")
                .append("]\n");
        if (select != null) {
            select.appendTree(sb, depth + 1);
        }
    }
}
