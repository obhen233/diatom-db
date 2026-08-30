package com.github.obhen233.auth;

import com.github.obhen233.auth.system.Mask;
import com.github.obhen233.auth.system.Privilege;
import com.github.obhen233.auth.system.RlsPolicy;
import com.github.obhen233.auth.system.Role;
import com.github.obhen233.auth.system.User;
import com.github.obhen233.exec.SqlExecException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 权限目录（P13）：用户/角色/权限/RLS 策略/列掩码的 CRUD + 有效权限计算。
 * <p>
 * 每次变更后全量持久化到 {@link AuthStore}（auth.bin）。有效权限 = 用户全部角色的权限并集；
 * {@link #readableColumns} 返回可读列集合（null = 全部列，即存在库级/表级读权限）。
 * 表名/列名/角色名统一小写规范化。
 */
public final class UserManager {

    private final Map<String, User> users = new ConcurrentHashMap<>();
    private final Map<String, Role> roles = new ConcurrentHashMap<>();
    private final List<RlsPolicy> policies = new CopyOnWriteArrayList<>();
    private final List<Mask> masks = new CopyOnWriteArrayList<>();
    private final AuthStore store;

    public UserManager(AuthStore store) {
        this.store = store;
        AuthStore.AuthData data = store.load();
        for (User u : data.users) {
            users.put(u.name(), u);
        }
        for (Role r : data.roles) {
            roles.put(r.name(), r);
        }
        policies.addAll(data.policies);
        masks.addAll(data.masks);
    }

    private void persist() {
        store.save(new AuthStore.AuthData(new ArrayList<>(users.values()),
                new ArrayList<>(roles.values()), new ArrayList<>(policies), new ArrayList<>(masks)));
    }

    // ==================== 用户 ====================

    /** 是否已存在任何用户（认证 opt-in 开关）。 */
    public boolean hasUsers() {
        return !users.isEmpty();
    }

    public User user(String name) {
        return users.get(normalize(name));
    }

    /** 全部用户（P28 信息模式 users 视图 / SHOW USERS）。 */
    public List<User> allUsers() {
        return new ArrayList<>(users.values());
    }

    /** 全部角色（P28 信息模式 roles 视图）。 */
    public List<Role> allRoles() {
        return new ArrayList<>(roles.values());
    }

    /** 全部 RLS 策略（P28 信息模式 rls_policies 视图）。 */
    public List<RlsPolicy> allPolicies() {
        return new ArrayList<>(policies);
    }

    /** 全部列掩码（P28 信息模式 masks 视图）。 */
    public List<Mask> allMasks() {
        return new ArrayList<>(masks);
    }

    public void createUser(String name, String passwordHash, boolean active) {
        createUser(name, "%", passwordHash, active);
    }

    /** P28：创建 {@code 'user'@'host'} 账号（host null/空 → {@code '%'} 任意主机）。 */
    public void createUser(String name, String host, String passwordHash, boolean active) {
        String n = normalize(name);
        if (users.containsKey(n)) {
            throw new SqlExecException("user already exists: " + name);
        }
        users.put(n, new User(n, host, passwordHash, active));
        persist();
    }

    public void dropUser(String name) {
        String n = normalize(name);
        if (users.remove(n) == null) {
            throw new SqlExecException("no such user: " + name);
        }
        persist();
    }

    // ==================== 角色 ====================

    public Role role(String name) {
        return roles.get(normalize(name));
    }

    public void createRole(String name) {
        String n = normalize(name);
        if (roles.containsKey(n)) {
            throw new SqlExecException("role already exists: " + name);
        }
        roles.put(n, new Role(n));
        persist();
    }

    public void dropRole(String name) {
        String n = normalize(name);
        if (roles.remove(n) == null) {
            throw new SqlExecException("no such role: " + name);
        }
        // 从所有用户移除该角色
        for (User u : users.values()) {
            u.revokeRole(n);
        }
        persist();
    }

    /** 向角色授予权限。 */
    public void grantPrivilege(String roleName, Privilege p) {
        Role r = requireRole(roleName);
        r.grant(p);
        persist();
    }

    /** 从角色撤销权限。 */
    public void revokePrivilege(String roleName, Privilege p) {
        requireRole(roleName).revoke(p);
        persist();
    }

    /** 把角色授予用户。 */
    public void grantRoleToUser(String roleName, String userName) {
        User u = requireUser(userName);
        requireRole(roleName);
        u.grantRole(roleName);
        persist();
    }

    /** 撤销用户上的角色。 */
    public void revokeRoleFromUser(String roleName, String userName) {
        User u = requireUser(userName);
        u.revokeRole(roleName);
        persist();
    }

    // ==================== RLS 策略 ====================

    public void createPolicy(String table, String predicate, Set<String> policyRoles) {
        String t = normalize(table);
        policies.removeIf(p -> p.table().equals(t) && sameRoles(p.roles(), policyRoles));
        policies.add(new RlsPolicy(t, predicate, policyRoles));
        persist();
    }

    /** 删除某表全部策略。 */
    public void dropPolicy(String table) {
        String t = normalize(table);
        policies.removeIf(p -> p.table().equals(t));
        persist();
    }

    public List<RlsPolicy> policiesFor(String table) {
        List<RlsPolicy> out = new ArrayList<>();
        for (RlsPolicy p : policies) {
            if (p.table().equalsIgnoreCase(table)) {
                out.add(p);
            }
        }
        return out;
    }

    // ==================== 列掩码 ====================

    public void createMask(String table, String column, Mask.Type type) {
        String t = normalize(table);
        String c = normalize(column);
        masks.removeIf(m -> m.table().equals(t) && m.column().equals(c));
        masks.add(new Mask(t, c, type));
        persist();
    }

    public void dropMask(String table, String column) {
        String t = normalize(table);
        String c = normalize(column);
        masks.removeIf(m -> m.table().equals(t) && m.column().equals(c));
        persist();
    }

    public Mask maskFor(String table, String column) {
        for (Mask m : masks) {
            if (m.table().equalsIgnoreCase(table) && m.column().equalsIgnoreCase(column)) {
                return m;
            }
        }
        return null;
    }

    // ==================== 有效权限 ====================

    /** 用户是否对 {@code table.column} 拥有 {@code action} 权限（column null = 只看表级覆盖）。 */
    public boolean can(User u, Privilege.Action action, String table, String column) {
        if (u == null) {
            return false;
        }
        for (String rn : u.roles()) {
            Role r = roles.get(rn);
            if (r == null) {
                continue;
            }
            for (Privilege p : r.privileges()) {
                if (p.covers(action, table, column)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 用户对表可读列集合：null = 全部列（有库级/表级读权限）；
     * 否则仅含列级读权限覆盖的列（可能为空 = 无读权限）。
     */
    public Set<String> readableColumns(User u, String table) {
        Set<String> cols = new TreeSet<>();
        for (String rn : u.roles()) {
            Role r = roles.get(rn);
            if (r == null) {
                continue;
            }
            for (Privilege p : r.privileges()) {
                if (!(p.action() == Privilege.Action.ALL || p.action() == Privilege.Action.SELECT)) {
                    continue;
                }
                switch (p.scope()) {
                    case GLOBAL:
                        return null;
                    case TABLE:
                        if (p.table().equalsIgnoreCase(table)) {
                            return null;
                        }
                        break;
                    case COLUMN:
                        if (p.table().equalsIgnoreCase(table) && p.column() != null) {
                            cols.add(p.column());
                        }
                        break;
                    default:
                        break;
                }
            }
        }
        return cols;
    }

    private User requireUser(String name) {
        User u = user(name);
        if (u == null) {
            throw new SqlExecException("no such user: " + name);
        }
        return u;
    }

    private Role requireRole(String name) {
        Role r = role(name);
        if (r == null) {
            throw new SqlExecException("no such role: " + name);
        }
        return r;
    }

    private static boolean sameRoles(Set<String> a, Set<String> b) {
        return new HashSet<>(a).equals(new HashSet<>(b));
    }

    private static String normalize(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }
}
