package com.github.obhen233.net.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 服务端响应包（P10 网络层）：OK / QUERY / ERROR 三种。
 * <p>
 * - {@link #ok(long, String)}：DML/DDL 结果（影响行数 + 消息）；
 * - {@link #query(List, List, List)}：SELECT 结果（列名/列类型/行，行值为规范化值
 *   Long/Double/String/byte[]/Boolean/null）；
 * - {@link #error(int, int, String)}：错误（解析错误带行列号，执行错误行列号 0）。
 * <p>
 * 线上编码见 {@link WireCodec#encodeResult}。
 */
public final class ResultPacket {

    public enum Kind { OK, QUERY, ERROR }

    private final Kind kind;
    private final long affectedRows;
    private final String message;
    private final List<String> columns;
    private final List<String> types;
    private final List<Object[]> rows;
    private final int errorLine;
    private final int errorCol;
    private final String errorMessage;
    private final int errorCode;

    private ResultPacket(Kind kind, long affectedRows, String message,
                         List<String> columns, List<String> types, List<Object[]> rows,
                         int errorLine, int errorCol, String errorMessage, int errorCode) {
        this.kind = kind;
        this.affectedRows = affectedRows;
        this.message = message;
        this.columns = columns == null ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(columns));
        this.types = types == null ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(types));
        this.rows = rows == null ? Collections.<Object[]>emptyList() : rows;
        this.errorLine = errorLine;
        this.errorCol = errorCol;
        this.errorMessage = errorMessage;
        this.errorCode = errorCode;
    }

    /** DML/DDL 成功响应。 */
    public static ResultPacket ok(long affectedRows, String message) {
        return new ResultPacket(Kind.OK, affectedRows, message, null, null, null, 0, 0, null, 0);
    }

    /** SELECT 结果响应。 */
    public static ResultPacket query(List<String> columns, List<String> types, List<Object[]> rows) {
        return new ResultPacket(Kind.QUERY, 0, null, columns, types, rows, 0, 0, null, 0);
    }

    /** 错误响应；解析错误传 line/col，执行错误传 0/0；错误码缺省 0（通用）。 */
    public static ResultPacket error(int line, int col, String message) {
        return error(line, col, message, 0);
    }

    /** 错误响应（P29）：额外携带数值错误码（0 = 未分类/通用）。 */
    public static ResultPacket error(int line, int col, String message, int code) {
        return new ResultPacket(Kind.ERROR, 0, null, null, null, null, line, col, message, code);
    }

    public Kind kind() {
        return kind;
    }

    /** OK 响应：影响行数。 */
    public long affectedRows() {
        return affectedRows;
    }

    /** OK 响应：结果消息。 */
    public String message() {
        return message;
    }

    /** QUERY 响应：列名。 */
    public List<String> columns() {
        return columns;
    }

    /** QUERY 响应：列类型（显示名，可能为空串）。 */
    public List<String> types() {
        return types;
    }

    /** QUERY 响应：行数据（每行 Object[] 规范化值）。 */
    public List<Object[]> rows() {
        return rows;
    }

    /** ERROR 响应：1 起始行号（执行错误为 0）。 */
    public int errorLine() {
        return errorLine;
    }

    /** ERROR 响应：1 起始列号（执行错误为 0）。 */
    public int errorCol() {
        return errorCol;
    }

    /** ERROR 响应：错误信息。 */
    public String errorMessage() {
        return errorMessage;
    }

    /** ERROR 响应：数值错误码（P29；0 = 未分类/通用码）。 */
    public int errorCode() {
        return errorCode;
    }
}
