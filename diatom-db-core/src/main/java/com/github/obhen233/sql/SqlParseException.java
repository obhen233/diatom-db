package com.github.obhen233.sql;

import com.github.obhen233.type.errorcode.ErrorCode;

/**
 * 解析异常：携带 1 起始的行号/列号，便于定位错误。
 * <p>
 * 词法错误（非法字符、未终止字符串）与语法错误（缺关键字、括号不配对等）共用此类。
 * <p>
 * P29：携带 {@link ErrorCode}（默认 {@link ErrorCode#PARSE_ERROR}），供各出口程序化识别。
 */
public final class SqlParseException extends RuntimeException {

    private final int line;
    private final int col;
    private final ErrorCode code;

    public SqlParseException(String message, int line, int col) {
        this(ErrorCode.PARSE_ERROR, message, line, col);
    }

    /** 指定错误码的解析异常（P29）。 */
    public SqlParseException(ErrorCode code, String message, int line, int col) {
        super(message);
        this.code = code == null ? ErrorCode.PARSE_ERROR : code;
        this.line = line;
        this.col = col;
    }

    /** 1 起始行号。 */
    public int line() {
        return line;
    }

    /** 1 起始列号。 */
    public int col() {
        return col;
    }

    /** 错误码（P29）；未显式指定时默认 {@link ErrorCode#PARSE_ERROR}。 */
    public ErrorCode errorCode() {
        return code;
    }

    /** 数值错误码。 */
    public int getErrorCode() {
        return code.code();
    }

    @Override
    public String getMessage() {
        return "SQL error at line " + line + ", col " + col + ": " + super.getMessage();
    }
}
