package com.github.obhen233.sql.ast;

/**
 * 字符集转换表达式（P14）：{@code CONVERT(expr USING charset)}。
 * <p>
 * 求值时把表达式值视为源连接字符集文本，按目标字符集 STRICT 编码（不可表示字符抛
 * {@link com.github.obhen233.exec.SqlExecException}）后解码返回字符串。
 */
public final class ConvertExpr extends Expression {

    private final Expression source;
    private final String charset;

    public ConvertExpr(Expression source, String charset) {
        if (source == null || charset == null || charset.trim().isEmpty()) {
            throw new IllegalArgumentException("source/charset must be non-null");
        }
        this.source = source;
        this.charset = charset;
    }

    public Expression source() {
        return source;
    }

    public String charset() {
        return charset;
    }

    @Override
    public String toString() {
        return "CONVERT(" + source + " USING " + charset + ")";
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("ConvertExpr[charset=").append(charset).append("]\n");
        source.appendTree(sb, depth + 1);
    }
}
