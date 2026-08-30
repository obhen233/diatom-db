package com.github.obhen233.sql.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * WITH [RECURSIVE] 公共表表达式（SQL99 CTE）语句：
 * {@code WITH [RECURSIVE] cte [(cols)] AS (SELECT [UNION [ALL] SELECT]) [, ...] SELECT ...}。
 * <p>
 * P31：非递归 CTE 按需物化复用；递归 CTE（锚点 + {@code UNION [ALL]} 递归项）迭代到不动点，
 * 由 {@code exec/cte/RecursiveCteOp} 执行。
 */
public final class WithStmt extends Statement {

    private final boolean recursive;
    private final List<Cte> ctes;
    private final SelectStmt select;

    public WithStmt(boolean recursive, List<Cte> ctes, SelectStmt select) {
        if (ctes == null || ctes.isEmpty()) {
            throw new IllegalArgumentException("ctes must be non-empty");
        }
        if (select == null) {
            throw new IllegalArgumentException("select must be non-null");
        }
        this.recursive = recursive;
        this.ctes = Collections.unmodifiableList(new ArrayList<>(ctes));
        this.select = select;
    }

    public boolean recursive() {
        return recursive;
    }

    public List<Cte> ctes() {
        return ctes;
    }

    public SelectStmt select() {
        return select;
    }

    /** 单个 CTE 定义：{@code name [(cols)] AS (anchor [UNION [ALL] recursiveTerm])}。 */
    public static final class Cte {
        private final String name;
        private final List<String> columns;     // 可选列名列表（可为空）
        private final SelectStmt anchor;        // 锚点（非递归体）
        private final SelectStmt recursiveTerm; // 递归 SELECT（可为 null = 非递归 CTE）
        private final boolean unionAll;         // UNION ALL（true）vs UNION（去重）

        public Cte(String name, List<String> columns, SelectStmt anchor,
                   SelectStmt recursiveTerm, boolean unionAll) {
            if (name == null || anchor == null) {
                throw new IllegalArgumentException("name and anchor must be non-null");
            }
            this.name = name;
            this.columns = columns == null ? Collections.<String>emptyList()
                    : new ArrayList<>(columns);
            this.anchor = anchor;
            this.recursiveTerm = recursiveTerm;
            this.unionAll = unionAll;
        }

        public String name() {
            return name;
        }

        public List<String> columns() {
            return columns;
        }

        public SelectStmt anchor() {
            return anchor;
        }

        public SelectStmt recursiveTerm() {
            return recursiveTerm;
        }

        public boolean unionAll() {
            return unionAll;
        }

        /** 是否为递归 CTE（含递归项）。 */
        public boolean isRecursive() {
            return recursiveTerm != null;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder(name);
            if (!columns.isEmpty()) {
                sb.append('(').append(joinStrings(columns, ", ")).append(')');
            }
            sb.append(" AS (").append(anchor);
            if (recursiveTerm != null) {
                sb.append(" UNION ").append(unionAll ? "ALL " : "").append(recursiveTerm);
            }
            return sb.append(')').toString();
        }

        private static String joinStrings(List<String> list, String sep) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    sb.append(sep);
                }
                sb.append(list.get(i));
            }
            return sb.toString();
        }
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("WITH ").append(recursive ? "RECURSIVE " : "");
        for (int i = 0; i < ctes.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(ctes.get(i));
        }
        sb.append(' ').append(select);
        return sb.toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("WithStmt[recursive=").append(recursive).append("]\n");
        for (Cte c : ctes) {
            pad(sb, depth + 1);
            sb.append("Cte ").append(c.name()).append('\n');
            c.anchor.appendTree(sb, depth + 2);
            if (c.recursiveTerm != null) {
                c.recursiveTerm.appendTree(sb, depth + 2);
            }
        }
        select.appendTree(sb, depth + 1);
    }
}
