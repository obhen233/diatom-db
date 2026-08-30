package com.github.obhen233.sql.ast;

/**
 * 循环语句（P21）：{@code WHILE cond DO body END WHILE}。
 * <p>
 * 条件为真时重复执行体；每次迭代前重新求值条件（0 次迭代 = 永不执行）。
 * 仅过程/函数/触发器体内合法。
 */
public final class WhileStmt extends Statement {

    private final Expression cond;
    private final Statement body;

    public WhileStmt(Expression cond, Statement body) {
        if (cond == null || body == null) {
            throw new IllegalArgumentException("cond/body must be non-null");
        }
        this.cond = cond;
        this.body = body;
    }

    public Expression cond() {
        return cond;
    }

    public Statement body() {
        return body;
    }

    @Override
    public String toString() {
        return "WHILE " + cond + " DO " + body + " END WHILE";
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("WhileStmt\n");
        cond.appendTree(sb, depth + 1);
        body.appendTree(sb, depth + 1);
    }
}
