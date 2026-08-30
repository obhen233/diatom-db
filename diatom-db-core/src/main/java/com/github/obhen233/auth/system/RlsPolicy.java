package com.github.obhen233.auth.system;

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 行级安全策略（P13）：{@code CREATE POLICY ON t USING (谓词) [FOR 'role',...]}。
 * <p>
 * 谓词为 SQL 表达式字符串，执行时经解析器白名单化为 {@link com.github.obhen233.sql.ast.Expression}
 * 并 AND 进该表扫描过滤（对所有引擎统一生效，与 MVCC 快照兼容）。策略适用角色集合为空 = 对所有用户生效。
 */
public final class RlsPolicy {

    private final String table;     // 规范化小写
    private final String predicate; // SQL 表达式文本
    private final Set<String> roles; // 适用角色（空 = 全部用户）

    public RlsPolicy(String table, String predicate, Set<String> roles) {
        if (table == null || table.isEmpty() || predicate == null || predicate.isEmpty()) {
            throw new IllegalArgumentException("table and predicate must be non-empty");
        }
        this.table = table.toLowerCase(Locale.ROOT);
        this.predicate = predicate;
        this.roles = roles == null || roles.isEmpty()
                ? Collections.<String>emptySet()
                : Collections.unmodifiableSet(new HashSet<>(roles));
    }

    /** 策略目标表（规范化小写）。 */
    public String table() {
        return table;
    }

    /** 行过滤谓词（SQL 表达式文本）。 */
    public String predicate() {
        return predicate;
    }

    /** 策略适用角色（空 = 全部用户）。 */
    public Set<String> roles() {
        return roles;
    }

    /** 对给定用户角色集合是否生效：适用角色为空或与用户角色有交集。 */
    public boolean appliesTo(Set<String> userRoles) {
        if (roles.isEmpty()) {
            return true;
        }
        if (userRoles == null || userRoles.isEmpty()) {
            return false;
        }
        for (String r : userRoles) {
            if (roles.contains(r)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String toString() {
        return "RlsPolicy[" + table + " USING (" + predicate + ") FOR " + roles + "]";
    }
}
