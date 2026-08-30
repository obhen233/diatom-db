package com.github.obhen233.sql.ast;

/**
 * 登录语句（P13）：{@code LOGIN 'user' PASSWORD 'pass'}。
 * <p>
 * 校验通过后把用户绑定到当前连接会话（{@link com.github.obhen233.exec.SessionState}），
 * 之后经访问控制检查的数据语句才被允许（认证启用时）。
 */
public final class LoginStmt extends Statement {

    private final String userName;
    private final String password;

    public LoginStmt(String userName, String password) {
        if (userName == null || userName.isEmpty()) {
            throw new IllegalArgumentException("user name must be non-empty");
        }
        this.userName = userName;
        this.password = password;
    }

    /** 登录用户名。 */
    public String userName() {
        return userName;
    }

    /** 明文密码（仅本次校验使用，不落盘）。 */
    public String password() {
        return password;
    }

    @Override
    public String toString() {
        return "LOGIN '" + userName + "' PASSWORD '***'";
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("LoginStmt[user=").append(userName).append("]\n");
    }
}
