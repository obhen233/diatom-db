package com.github.obhen233.exec.cte;

import com.github.obhen233.exec.QueryResult;
import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.exec.Values;
import com.github.obhen233.sql.ast.SelectStmt;
import com.github.obhen233.sql.ast.WithStmt;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 递归 CTE 执行（SQL99 P31）：锚点 SELECT 建立初始行集 → 迭代执行递归项直至不动点。
 * <p>
 * 语义：{@code UNION} 去重（行级，数值跨类型归一化）、{@code UNION ALL} 不去重；
 * 每轮递归项以「上一轮输出」为工作集可见（{@link CteTable#setRows}），收集到该轮
 * 新行后替换。防护：迭代次数上限 {@link #MAX_ITERATIONS}、总行数上限 {@link #MAX_ROWS}，
 * 超出抛 {@link SqlExecException}（防逻辑错误导致的无限递归）。
 */
public final class RecursiveCteOp {

    /** 最大迭代轮数。 */
    public static final int MAX_ITERATIONS = 1000;

    /** 最大结果行数。 */
    public static final long MAX_ROWS = 100000L;

    private final WithStmt.Cte cte;
    private final Map<String, CteTable> ctes; // 先序 CTE + 自引用（工作集）
    private final SelectExecutor executor;

    public RecursiveCteOp(WithStmt.Cte cte, Map<String, CteTable> ctes, SelectExecutor executor) {
        this.cte = cte;
        this.ctes = ctes;
        this.executor = executor;
    }

    /** 迭代到不动点，返回物化（收敛后全量）CTE 表。 */
    public CteTable run() {
        if (cte.recursiveTerm() == null) {
            throw new IllegalArgumentException("not a recursive CTE: " + cte.name());
        }
        // 锚点：不得引用自身（递归仅发生在递归项）
        QueryResult base = executor.execute(cte.anchor());
        List<String> colNames = base.columns();
        List<String> typeNames = base.types();
        List<Object[]> all = new ArrayList<>();
        Set<RowKey> seen = new HashSet<>();
        List<Object[]> working = new ArrayList<>();
        for (Object[] r : base.rows()) {
            if (cte.unionAll() || seen.add(new RowKey(r))) {
                all.add(r);
                working.add(r);
            }
        }
        CteTable self = new CteTable(cte.name(), colNames, typeNames, working);
        ctes.put(cte.name(), self);

        int iterations = 0;
        while (!working.isEmpty()) {
            if (++iterations > MAX_ITERATIONS) {
                throw new SqlExecException("recursive CTE exceeded maximum iterations ("
                        + MAX_ITERATIONS + "); possible infinite recursion");
            }
            if (all.size() > MAX_ROWS) {
                throw new SqlExecException("recursive CTE exceeded maximum rows (" + MAX_ROWS + ")");
            }
            self.setRows(working);
            QueryResult r = executor.execute(cte.recursiveTerm());
            List<Object[]> next = new ArrayList<>();
            for (Object[] row : r.rows()) {
                if (all.size() + next.size() + 1 > MAX_ROWS) {
                    throw new SqlExecException("recursive CTE exceeded maximum rows (" + MAX_ROWS + ")");
                }
                if (cte.unionAll() || seen.add(new RowKey(row))) {
                    all.add(row);
                    next.add(row);
                }
            }
            working = next;
        }
        self.setRows(all);
        return self;
    }

    /** 行去重键：按 {@link Values#keyEquals(Object, Object)}/keyHash 判等（1 与 1.0 同键）。 */
    private static final class RowKey {
        private final Object[] row;

        RowKey(Object[] row) {
            this.row = row;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof RowKey)) {
                return false;
            }
            Object[] b = ((RowKey) o).row;
            if (row.length != b.length) {
                return false;
            }
            for (int i = 0; i < row.length; i++) {
                if (!Values.keyEquals(row[i], b[i])) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public int hashCode() {
            int h = 1;
            for (Object v : row) {
                h = 31 * h + Values.keyHash(v);
            }
            return h;
        }
    }
}
