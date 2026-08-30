package com.github.obhen233.auth.system;

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * 角色（P13）：一组权限的集合，通过 {@code GRANT 'role' TO 'user'} 授予用户后生效。
 * 权限在角色上累积；有效权限 = 用户全部角色的权限并集。
 */
public final class Role {

    private final String name; // 规范化小写
    private final Set<Privilege> privileges = new HashSet<>();

    public Role(String name) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("role name must be non-empty");
        }
        this.name = name.toLowerCase(Locale.ROOT);
    }

    /** 角色名（规范化小写）。 */
    public String name() {
        return name;
    }

    /** 角色已拥有的权限（只读视图）。 */
    public Set<Privilege> privileges() {
        return Collections.unmodifiableSet(privileges);
    }

    /** 授予权限（去重）。 */
    public void grant(Privilege p) {
        privileges.add(p);
    }

    /** 撤销权限（不存在则忽略）。 */
    public void revoke(Privilege p) {
        privileges.remove(p);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Role)) {
            return false;
        }
        return name.equals(((Role) o).name);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name);
    }

    @Override
    public String toString() {
        return "Role[" + name + ", " + privileges.size() + " privilege(s)]";
    }
}
