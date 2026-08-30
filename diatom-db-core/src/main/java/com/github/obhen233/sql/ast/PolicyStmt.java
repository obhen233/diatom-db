package com.github.obhen233.sql.ast;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 行级安全策略语句（P13）：{@code CREATE POLICY ON t [FOR 'r',...|FOR ALL] USING (谓词)} /
 * {@code DROP POLICY ON t}。
 * <p>
 * 谓词为 SQL 表达式文本，执行时解析为表达式并 AND 进该表扫描过滤（RLS）。
 * 适用角色为空集合 = 对所有用户生效。
 */
public final class PolicyStmt extends Statement {

    private final boolean drop;
    private final String table;
    private final String predicate; // DROP 为 null
    private final Set<String> roles; // 空 = 全部用户

    public PolicyStmt(boolean drop, String table, String predicate, Set<String> roles) {
        if (table == null || table.isEmpty()) {
            throw new IllegalArgumentException("table must be non-empty");
        }
        this.drop = drop;
        this.table = table;
        this.predicate = predicate;
        this.roles = roles == null || roles.isEmpty()
                ? Collections.<String>emptySet()
                : Collections.unmodifiableSet(new LinkedHashSet<>(roles));
    }

    public boolean drop() {
        return drop;
    }

    public String table() {
        return table;
    }

    /** 行过滤谓词（SQL 表达式文本）；DROP 为 null。 */
    public String predicate() {
        return predicate;
    }

    /** 策略适用角色（空 = 全部用户）。 */
    public Set<String> roles() {
        return roles;
    }

    @Override
    public String toString() {
        if (drop) {
            return "DROP POLICY ON " + table;
        }
        return "CREATE POLICY ON " + table + " FOR " + (roles.isEmpty() ? "ALL" : roles)
                + " USING (" + predicate + ")";
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("PolicyStmt[").append(drop ? "DROP" : "CREATE").append(", table=").append(table)
                .append(", roles=").append(roles)
                .append(drop ? "" : ", predicate=" + predicate).append("]\n");
    }
}
