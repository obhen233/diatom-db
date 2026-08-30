package com.github.obhen233.sql.ast;

/**
 * 登出语句（P13）：{@code LOGOUT}，清除当前连接会话的认证用户。
 */
public final class LogoutStmt extends Statement {

    @Override
    public String toString() {
        return "LOGOUT";
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("LogoutStmt\n");
    }
}
