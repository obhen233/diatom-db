package com.github.obhen233.sql.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 条件语句（P21）：{@code IF cond THEN body [ELSEIF cond THEN body]* [ELSE body] END IF}。
 * <p>
 * 条件按声明顺序求值，首个为真者执行对应体并退出；全假执行 ELSE 体（无则为空）。
 * 仅过程/函数/触发器体内合法。
 */
public final class IfStmt extends Statement {

    /** IF/ELSEIF 分支：条件 + 体。 */
    public static final class Branch {
        private final Expression cond;
        private final Statement body;

        public Branch(Expression cond, Statement body) {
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
    }

    private final List<Branch> branches;
    private final Statement elseBody; // 可为 null

    public IfStmt(List<Branch> branches, Statement elseBody) {
        if (branches == null || branches.isEmpty()) {
            throw new IllegalArgumentException("branches must be non-empty");
        }
        this.branches = Collections.unmodifiableList(new ArrayList<>(branches));
        this.elseBody = elseBody;
    }

    public List<Branch> branches() {
        return branches;
    }

    public Statement elseBody() {
        return elseBody;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("IF ").append(branches.get(0).cond())
                .append(" THEN ").append(branches.get(0).body());
        for (int i = 1; i < branches.size(); i++) {
            sb.append(" ELSEIF ").append(branches.get(i).cond())
                    .append(" THEN ").append(branches.get(i).body());
        }
        if (elseBody != null) {
            sb.append(" ELSE ").append(elseBody);
        }
        return sb.append(" END IF").toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("IfStmt\n");
        for (Branch b : branches) {
            pad(sb, depth + 1);
            sb.append("IF\n");
            b.cond().appendTree(sb, depth + 2);
            b.body().appendTree(sb, depth + 2);
        }
        if (elseBody != null) {
            pad(sb, depth + 1);
            sb.append("ELSE\n");
            elseBody.appendTree(sb, depth + 2);
        }
    }
}
