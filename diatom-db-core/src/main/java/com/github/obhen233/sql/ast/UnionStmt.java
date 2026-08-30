package com.github.obhen233.sql.ast;

/**
 * UNION 集合运算语句（F2 顶层）：{@code SELECT ... UNION [ALL] SELECT ...}。
 * <p>
 * 左深嵌套表达链式 {@code a UNION b UNION c}（右端仍为 {@link SelectStmt}；
 * 链式时外层 UnionStmt 的右端为内层 UnionStmt）。两分支列数须一致；
 * {@code UNION}（去重）与 {@code UNION ALL}（保留重复）两种语义由执行器区分。
 * 尾随整体 ORDER BY / PAGE 本轮不支持（各分支可自带）。
 */
public final class UnionStmt extends Statement {

    private final Statement left;   // SelectStmt 或 UnionStmt（链式）
    private final boolean all;
    private final Statement right;  // SelectStmt 或 UnionStmt（链式）

    public UnionStmt(Statement left, boolean all, Statement right) {
        if (left == null || right == null) {
            throw new IllegalArgumentException("left/right must be non-null");
        }
        if (!(left instanceof SelectStmt) && !(left instanceof UnionStmt)) {
            throw new IllegalArgumentException("UNION operand must be SELECT or UNION");
        }
        if (!(right instanceof SelectStmt) && !(right instanceof UnionStmt)) {
            throw new IllegalArgumentException("UNION operand must be SELECT or UNION");
        }
        this.left = left;
        this.all = all;
        this.right = right;
    }

    public Statement left() {
        return left;
    }

    public boolean all() {
        return all;
    }

    public Statement right() {
        return right;
    }

    @Override
    public String toString() {
        return left + (all ? " UNION ALL " : " UNION ") + right;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("UnionStmt[all=").append(all).append("]\n");
        left.appendTree(sb, depth + 1);
        right.appendTree(sb, depth + 1);
    }
}
