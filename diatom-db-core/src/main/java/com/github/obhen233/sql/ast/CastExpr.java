package com.github.obhen233.sql.ast;

import com.github.obhen233.type.DataType;

/**
 * 类型转换表达式（P14）：{@code CAST(expr AS type[(n)] [CHARACTER SET cs])}。
 * <p>
 * 目标类型：数值（INT/BIGINT/FLOAT/DOUBLE）、VARCHAR（可选 CHARACTER SET）、VARBINARY
 * （必须 CHARACTER SET 确定编码）。求值见 {@link com.github.obhen233.exec.ExprEvaluator}。
 */
public final class CastExpr extends Expression {

    private final Expression source;
    private final DataType type;
    private final Integer length; // VARCHAR(n)/VARBINARY(n) 的 n，可为 null
    private final String charset; // CHARACTER SET cs，可为 null

    public CastExpr(Expression source, DataType type, Integer length, String charset) {
        if (source == null || type == null) {
            throw new IllegalArgumentException("source/type must be non-null");
        }
        this.source = source;
        this.type = type;
        this.length = length;
        this.charset = charset;
    }

    public Expression source() {
        return source;
    }

    public DataType type() {
        return type;
    }

    /** 长度参数（VARCHAR(n) 的 n）；无返回 null。 */
    public Integer length() {
        return length;
    }

    /** 目标字符集名；无返回 null。 */
    public String charset() {
        return charset;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("CAST(").append(source).append(" AS ").append(type);
        if (length != null) {
            sb.append('(').append(length).append(')');
        }
        if (charset != null) {
            sb.append(" CHARACTER SET ").append(charset);
        }
        return sb.append(')').toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("CastExpr[type=").append(type)
                .append(length == null ? "" : "(" + length + ")")
                .append(charset == null ? "" : ", charset=" + charset)
                .append("]\n");
        source.appendTree(sb, depth + 1);
    }
}
