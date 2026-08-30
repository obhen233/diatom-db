package com.github.obhen233.sql.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 复合语句块（P21）：{@code BEGIN stmt; stmt; ... END}。
 * <p>
 * 存储过程/触发器/存储函数体：语句按声明顺序执行；变量（DECLARE）与参数构成块的
 * 变量作用域。仅过程体/触发器体内合法，顶层执行由 Executor 拒绝。
 */
public final class BlockStmt extends Statement {

    private final List<Statement> statements;

    public BlockStmt(List<Statement> statements) {
        this.statements = statements == null ? Collections.<Statement>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(statements));
    }

    public List<Statement> statements() {
        return statements;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("BEGIN");
        for (Statement s : statements) {
            sb.append(' ').append(s).append(';');
        }
        return sb.append(" END").toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("BlockStmt\n");
        for (Statement s : statements) {
            s.appendTree(sb, depth + 1);
        }
    }
}
