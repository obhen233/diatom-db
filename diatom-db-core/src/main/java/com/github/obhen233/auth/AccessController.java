package com.github.obhen233.auth;

import com.github.obhen233.auth.system.Mask;
import com.github.obhen233.auth.system.Privilege;
import com.github.obhen233.auth.system.RlsPolicy;
import com.github.obhen233.auth.system.User;
import com.github.obhen233.exec.SessionState;
import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.sql.Parser;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.type.errorcode.ErrorCode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * 访问控制门面（P13）：认证（登录/登出）+ 授权（读/写权限校验）+ RLS 谓词解析 + 列脱敏。
 * <p>
 * 认证 opt-in：目录中无任何用户时匿名全放行（保持既有行为），一旦存在用户则所有数据语句
 * 须先 {@link #login}（未登录抛 {@code authentication required}）。当前用户经
 * {@link com.github.obhen233.exec.SessionState#user()} 绑定到连接。
 */
public final class AccessController {

    private final UserManager users;
    private final Authenticator authenticator;

    public AccessController(UserManager users, Authenticator authenticator) {
        this.users = users;
        this.authenticator = authenticator;
    }

    public UserManager users() {
        return users;
    }

    public Authenticator authenticator() {
        return authenticator;
    }

    // ==================== 认证 ====================

    /** 登录：校验用户名/主机模式/密码/启用状态，成功后绑定到会话。 */
    public void login(SessionState session, String userName, String password) {
        User u = users.user(userName);
        if (u == null || !u.active()
                || !NetworkPermission.matches(session.host(), u.host())
                || !authenticator.verify(password, u.passwordHash())) {
            throw new SqlExecException(ErrorCode.INVALID_USER_OR_PASSWORD, "invalid user or password");
        }
        session.login(u);
    }

    public void logout(SessionState session) {
        session.logout();
    }

    /** 认证 opt-in：无用户 → 匿名放行；有用户 → 未登录抛错。 */
    public void requireAuth(SessionState session) {
        if (!users.hasUsers()) {
            return;
        }
        if (session.user() == null) {
            throw new SqlExecException(ErrorCode.AUTHENTICATION_REQUIRED, "authentication required");
        }
    }

    // ==================== 授权 ====================

    /** 表级动作校验（SELECT/INSERT/UPDATE/DELETE）：无权限抛 permission denied。 */
    public void checkAction(SessionState session, Privilege.Action action, String table) {
        requireAuth(session);
        User u = session.user();
        if (u == null) {
            return; // 匿名且无用户：放行
        }
        if (!users.can(u, action, table, null)) {
            throw new SqlExecException(ErrorCode.PERMISSION_DENIED,
                    "permission denied for " + action + " on table '" + table + "'");
        }
    }

    /**
     * 表可读列集合（SELECT 用）：null = 全部列可读；非空 = 仅这些列可读；
     * 空 = 无任何读权限（抛错）。
     */
    public Set<String> readableColumns(SessionState session, String table) {
        requireAuth(session);
        User u = session.user();
        if (u == null) {
            return null; // 匿名且无用户：全部可读
        }
        Set<String> cols = users.readableColumns(u, table);
        if (cols != null && cols.isEmpty()) {
            throw new SqlExecException(ErrorCode.PERMISSION_DENIED,
                    "permission denied for SELECT on table '" + table + "'");
        }
        return cols;
    }

    // ==================== RLS ====================

    /** 用户在该表上的 RLS 谓词（解析为表达式，供扫描过滤 AND 进 WHERE）。 */
    public List<Expression> rlsPredicates(SessionState session, String table) {
        User u = session.user();
        if (u == null) {
            return Collections.emptyList();
        }
        Set<String> userRoles = u.roles();
        List<Expression> out = new ArrayList<>();
        for (RlsPolicy p : users.policiesFor(table)) {
            if (p.appliesTo(userRoles)) {
                try {
                    out.add(Parser.parseExpression(p.predicate()));
                } catch (RuntimeException e) {
                    throw new SqlExecException("invalid RLS policy predicate on '" + table + "': "
                            + e.getMessage(), e);
                }
            }
        }
        return out;
    }

    // ==================== 列脱敏 ====================

    public Mask maskFor(String table, String column) {
        return users.maskFor(table, column);
    }

    /** 应用掩码：FULL=***；PARTIAL=保留首 3 尾 4；HASH=SHA-256 十六进制。返回 String（显示用途）。 */
    public String maskValue(Mask.Type type, Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value);
        switch (type) {
            case FULL:
                return "***";
            case PARTIAL:
                return partial(s);
            case HASH:
                return sha256Hex(s);
            default:
                return s;
        }
    }

    private static String partial(String s) {
        if (s.length() <= 7) {
            return "***";
        }
        return s.substring(0, 3) + "****" + s.substring(s.length() - 4);
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
