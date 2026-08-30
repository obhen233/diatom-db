package com.github.obhen233.exec.proc;

import com.github.obhen233.exec.SqlExecException;

/**
 * P21 存储过程 SIGNAL 抛出的运行期异常（P21）：携带 SQLSTATE 与消息，沿调用链向上传播，
 * 顶层 CALL / UDF 处作为 {@link SqlExecException} 呈现给调用方。
 * <p>
 * 过程体内不支持异常处理器（DECLARE HANDLER），故 SIGNAL 总是向顶层传播。
 */
public final class SignalException extends SqlExecException {

    private final String sqlstate;

    public SignalException(String sqlstate, String message) {
        super(message);
        this.sqlstate = sqlstate == null ? "45000" : sqlstate;
    }

    /** SQLSTATE（5 字符，如 "45000"）。 */
    public String sqlstate() {
        return sqlstate;
    }

    @Override
    public String getMessage() {
        String m = super.getMessage();
        return "SQLSTATE " + sqlstate + (m == null ? "" : ": " + m);
    }
}
