package com.github.obhen233.sql.ast;

import com.github.obhen233.auth.system.Privilege;

import java.util.Collections;
import java.util.List;

/**
 * 授权/撤销语句（P13）：{@code GRANT/REVOKE}。
 * <p>
 * 两种形态：
 * <ul>
 *   <li>权限（{@link Kind#PRIVILEGE}）：{@code GRANT SELECT(a,b) ON t TO 'role'} /
 *       {@code REVOKE SELECT ON * FROM 'role'} —— 对象权限授予/撤销角色（多列展开为多个权限）。</li>
 *   <li>角色（{@link Kind#ROLE}）：{@code GRANT 'role' TO 'user'} /
 *       {@code REVOKE 'role' FROM 'user'} —— 角色授予/撤销用户。</li>
 * </ul>
 */
public final class GrantStmt extends Statement {

    /** 授权形态。 */
    public enum Kind { PRIVILEGE, ROLE }

    private final boolean revoke;
    private final Kind kind;
    /** 对象权限集合（PRIVILEGE 形态；ROLE 形态为空）。 */
    private final List<Privilege> privileges;
    /** PRIVILEGE 形态 = 被授予角色名；ROLE 形态 = 被授予/撤销的角色名。 */
    private final String roleName;
    /** ROLE 形态 = 目标用户名（PRIVILEGE 形态为 null）。 */
    private final String userName;

    private GrantStmt(boolean revoke, Kind kind, List<Privilege> privileges, String roleName, String userName) {
        this.revoke = revoke;
        this.kind = kind;
        this.privileges = privileges;
        this.roleName = roleName;
        this.userName = userName;
    }

    /** 对象权限授予/撤销：{@code GRANT|REVOKE <priv> ON <scope> TO|FROM 'role'}。 */
    public static GrantStmt privilege(boolean revoke, List<Privilege> privileges, String roleName) {
        if (privileges == null || privileges.isEmpty() || roleName == null || roleName.isEmpty()) {
            throw new IllegalArgumentException("privileges and roleName must be non-empty");
        }
        return new GrantStmt(revoke, Kind.PRIVILEGE,
                Collections.unmodifiableList(privileges), roleName, null);
    }

    /** 角色授予/撤销：{@code GRANT|REVOKE 'role' TO|FROM 'user'}。 */
    public static GrantStmt role(boolean revoke, String roleName, String userName) {
        if (roleName == null || roleName.isEmpty() || userName == null || userName.isEmpty()) {
            throw new IllegalArgumentException("roleName and userName must be non-empty");
        }
        return new GrantStmt(revoke, Kind.ROLE, Collections.<Privilege>emptyList(), roleName, userName);
    }

    public boolean revoke() {
        return revoke;
    }

    public Kind kind() {
        return kind;
    }

    /** 对象权限集合（PRIVILEGE 形态）。 */
    public List<Privilege> privileges() {
        return privileges;
    }

    /** PRIVILEGE 形态 = 被授予角色；ROLE 形态 = 被授予/撤销的角色。 */
    public String roleName() {
        return roleName;
    }

    /** ROLE 形态 = 目标用户；PRIVILEGE 形态为 null。 */
    public String userName() {
        return userName;
    }

    @Override
    public String toString() {
        String verb = revoke ? "REVOKE " : "GRANT ";
        if (kind == Kind.PRIVILEGE) {
            StringBuilder sb = new StringBuilder(verb);
            for (int i = 0; i < privileges.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(privileges.get(i));
            }
            sb.append(' ').append(revoke ? "FROM" : "TO").append(" '").append(roleName).append('\'');
            return sb.toString();
        }
        return verb + "'" + roleName + "' " + (revoke ? "FROM" : "TO") + " '" + userName + "'";
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("GrantStmt[").append(revoke ? "REVOKE" : "GRANT").append(' ')
                .append(kind == Kind.PRIVILEGE ? privileges.toString()
                        : "'" + roleName + "' TO '" + userName + "'")
                .append("]\n");
    }
}
