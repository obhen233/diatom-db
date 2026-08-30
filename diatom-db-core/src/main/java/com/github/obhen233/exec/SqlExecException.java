package com.github.obhen233.exec;

import com.github.obhen233.type.errorcode.ErrorCode;

/**
 * 执行期错误（运行时异常）：未知表/列、类型不匹配、聚合使用不当、函数不存在等。
 * <p>
 * 与解析期错误（{@link com.github.obhen233.sql.SqlParseException}）区分——执行期不携带行列号。
 * <p>
 * P29：携带 {@link ErrorCode}（默认 {@link ErrorCode#EXEC_ERROR}），供各出口程序化识别。
 */
public class SqlExecException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final ErrorCode code;

    public SqlExecException(String message) {
        this(ErrorCode.EXEC_ERROR, message, null);
    }

    public SqlExecException(String message, Throwable cause) {
        this(ErrorCode.EXEC_ERROR, message, cause);
    }

    /** 指定错误码（P29）。 */
    public SqlExecException(ErrorCode code, String message) {
        this(code, message, null);
    }

    /** 指定错误码 + 起因（P29）。 */
    public SqlExecException(ErrorCode code, String message, Throwable cause) {
        super(message, cause);
        this.code = code == null ? ErrorCode.EXEC_ERROR : code;
    }

    /** 错误码；未显式指定时默认 {@link ErrorCode#EXEC_ERROR}。 */
    public ErrorCode errorCode() {
        return code;
    }

    /** 数值错误码。 */
    public int getErrorCode() {
        return code.code();
    }
}
