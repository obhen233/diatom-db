package com.github.obhen233.auth.system;

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * 用户账户（P13）：登录名 + PBKDF2 密码哈希 + 启用状态 + 所属角色。
 * <p>
 * 密码哈希由 {@link com.github.obhen233.auth.Authenticator} 生成/校验，本类只存哈希不存明文。
 * 角色以名称引用（{@link Role#name()}），在 {@code UserManager} 中解析。
 * <p>
 * P28 host 级网络权限：{@code 'user'@'host'} 账号，{@link #host()} 为允许连接的主机模式
 * （{@code %} / 前缀{@code 192.168.%} / CIDR{@code 10.0.0.0/8} / 精确），缺省 {@code '%'}
 * （任意主机）。匹配规则见 {@link com.github.obhen233.auth.NetworkPermission}。
 */
public final class User {

    private final String name; // 规范化小写
    private final String host; // P28 允许主机模式；默认 '%'
    private String passwordHash;
    private boolean active;
    private final Set<String> roles = new HashSet<>();

    public User(String name, String passwordHash, boolean active) {
        this(name, "%", passwordHash, active);
    }

    /** P28：指定主机模式（null/空 → {@code '%'} 任意主机）。 */
    public User(String name, String host, String passwordHash, boolean active) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("user name must be non-empty");
        }
        this.name = name.toLowerCase(Locale.ROOT);
        this.host = (host == null || host.isEmpty()) ? "%" : host;
        this.passwordHash = passwordHash;
        this.active = active;
    }

    /** 登录名（规范化小写）。 */
    public String name() {
        return name;
    }

    /** P28 允许连接的主机模式（{@code '%'} = 任意主机；缺省）。 */
    public String host() {
        return host;
    }

    /** 密码哈希（PBKDF2 存根）。 */
    public String passwordHash() {
        return passwordHash;
    }

    public void setPasswordHash(String hash) {
        this.passwordHash = hash;
    }

    /** 账户是否启用（禁用账户禁止登录）。 */
    public boolean active() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }

    /** 所属角色名集合（只读视图）。 */
    public Set<String> roles() {
        return Collections.unmodifiableSet(roles);
    }

    /** 授予角色。 */
    public void grantRole(String roleName) {
        roles.add(roleName.toLowerCase(Locale.ROOT));
    }

    /** 撤销角色。 */
    public void revokeRole(String roleName) {
        roles.remove(roleName.toLowerCase(Locale.ROOT));
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof User)) {
            return false;
        }
        return name.equals(((User) o).name);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name);
    }

    @Override
    public String toString() {
        return "User[" + name + "@" + host + ", active=" + active + ", roles=" + roles + "]";
    }
}
