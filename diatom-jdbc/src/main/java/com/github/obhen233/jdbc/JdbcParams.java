package com.github.obhen233.jdbc;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;

/**
 * 预处理语句占位符扫描 + 安全字面量渲染（P11 注入防护）。
 * <p>
 * 逐字符扫描 SQL，把代码态下的 {@code ?} 替换为参数的 SQL 字面量；字符串字面量（单引号，
 * 含 {@code ''} 转义）、反引号标识符、{@code --} 行注释、{@code /* *\/} 块注释内的
 * {@code ?} 一律不算占位符（保持原样）。字符串参数渲染时把 {@code '} 转义为 {@code ''}，
 * 从根本上杜绝注入。
 * <p>
 * 由于解析器不支持十六进制字面量，{@code byte[]} 参数不支持（抛
 * {@link SQLFeatureNotSupportedException}）；VARBINARY 列请以 VARCHAR 形式存储。
 */
final class JdbcParams {

    private JdbcParams() {
    }

    /** 扫描态：0=代码，1=字符串字面量，2=反引号标识符，3=行注释，4=块注释。 */
    private static final int CODE = 0;
    private static final int STRING = 1;
    private static final int QUOTED_IDENT = 2;
    private static final int LINE_COMMENT = 3;
    private static final int BLOCK_COMMENT = 4;

    /**
     * 渲染：把 {@code ?} 占位符按顺序替换为参数字面量。占位符个数必须与参数个数一致，
     * 否则抛 {@link SQLException}。
     */
    static String render(String sql, List<Object> params) throws SQLException {
        StringBuilder out = new StringBuilder(sql.length() + 16);
        int n = sql.length();
        int paramIdx = 0;
        int state = CODE;
        for (int i = 0; i < n; i++) {
            char c = sql.charAt(i);
            switch (state) {
                case STRING:
                    out.append(c);
                    if (c == '\'') {
                        if (i + 1 < n && sql.charAt(i + 1) == '\'') {
                            out.append(sql.charAt(i + 1));
                            i++;
                        } else {
                            state = CODE;
                        }
                    }
                    break;
                case QUOTED_IDENT:
                    out.append(c);
                    if (c == '`') {
                        state = CODE;
                    }
                    break;
                case LINE_COMMENT:
                    out.append(c);
                    if (c == '\n') {
                        state = CODE;
                    }
                    break;
                case BLOCK_COMMENT:
                    out.append(c);
                    if (c == '*' && i + 1 < n && sql.charAt(i + 1) == '/') {
                        out.append(sql.charAt(i + 1));
                        i++;
                        state = CODE;
                    }
                    break;
                default: // CODE
                    if (c == '\'') {
                        out.append(c);
                        state = STRING;
                    } else if (c == '`') {
                        out.append(c);
                        state = QUOTED_IDENT;
                    } else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                        out.append("--");
                        i++;
                        state = LINE_COMMENT;
                    } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                        out.append("/*");
                        i++;
                        state = BLOCK_COMMENT;
                    } else if (c == '?') {
                        if (paramIdx >= params.size()) {
                            throw new SQLException("too few parameters: needed " + (paramIdx + 1)
                                    + ", supplied " + params.size());
                        }
                        out.append(literal(params.get(paramIdx++)));
                    } else {
                        out.append(c);
                    }
            }
        }
        if (state == STRING) {
            throw new SQLException("unterminated string literal in prepared statement");
        }
        if (paramIdx < params.size()) {
            throw new SQLException("too many parameters: supplied " + params.size()
                    + ", used " + paramIdx);
        }
        return out.toString();
    }

    /** 值 → SQL 字面量；字符串做 {@code ''} 转义（注入防护）。 */
    static String literal(Object v) throws SQLException {
        if (v == null) {
            return "NULL";
        }
        if (v instanceof byte[]) {
            throw new SQLFeatureNotSupportedException(
                    "VARBINARY parameter not supported (no hex literal in parser); bind as String instead");
        }
        if (v instanceof String) {
            return quote((String) v);
        }
        if (v instanceof Boolean) {
            return ((Boolean) v) ? "TRUE" : "FALSE";
        }
        if (v instanceof Number) {
            if (v instanceof Double || v instanceof Float) {
                double d = ((Number) v).doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    throw new SQLException("non-finite number cannot be bound as a parameter");
                }
                return Double.toString(d);
            }
            if (v instanceof BigDecimal) {
                return ((BigDecimal) v).toPlainString();
            }
            return Long.toString(((Number) v).longValue());
        }
        if (v instanceof java.util.Date) {
            return quote(v.toString()); // java.sql.Date/Time/Timestamp → 引号字符串
        }
        return quote(String.valueOf(v));
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('\'');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'') {
                sb.append("''");
            } else {
                sb.append(c);
            }
        }
        sb.append('\'');
        return sb.toString();
    }
}
