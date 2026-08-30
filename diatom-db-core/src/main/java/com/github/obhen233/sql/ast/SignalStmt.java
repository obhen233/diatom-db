package com.github.obhen233.sql.ast;

/**
 * 显式抛错语句（P21）：{@code SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = '...'}。
 * <p>
 * 执行时抛 {@code SignalException}（含 SQLSTATE 与消息），沿调用链向上传播；
 * 顶层 CALL 处转为 {@code SqlExecException}。仅过程/函数/触发器体内合法。
 */
public final class SignalStmt extends Statement {

    private final String sqlstate;
    private final String message;

    public SignalStmt(String sqlstate, String message) {
        this.sqlstate = sqlstate == null ? "45000" : sqlstate;
        this.message = message;
    }

    public String sqlstate() {
        return sqlstate;
    }

    public String message() {
        return message;
    }

    @Override
    public String toString() {
        return "SIGNAL SQLSTATE '" + sqlstate + "'"
                + (message == null ? "" : " SET MESSAGE_TEXT = '" + message + "'");
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("SignalStmt ").append(toString()).append('\n');
    }
}
