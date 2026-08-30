package com.github.obhen233.sql.ast;

/**
 * 字面量：整数 / 浮点 / 字符串 / 布尔 / NULL。
 * <p>
 * 数值由 {@link #number(String)} 依据文本形态（含 '.'/指数则 DOUBLE，否则 INT）决定种类；
 * 值对象为 {@code Long}/{@code Double}/{@code String}/{@code Boolean}/{@code null}。
 */
public final class LiteralExpr extends Expression {

    /** 字面量种类。 */
    public enum Kind { INT, DOUBLE, STRING, BOOL, NULL }

    private final Kind kind;
    private final Object value;

    private LiteralExpr(Kind kind, Object value) {
        this.kind = kind;
        this.value = value;
    }

    /** 整数字面量（#24 B5：溢出检查在解析器层完成，避免裸 NumberFormatException）。 */
    public static LiteralExpr intValue(long v) {
        return new LiteralExpr(Kind.INT, v);
    }

    /** 浮点字面量。 */
    public static LiteralExpr doubleValue(double v) {
        return new LiteralExpr(Kind.DOUBLE, v);
    }

    /** 数值字面量：含小数点或指数为 DOUBLE，否则 INT（调用方须保证文本不溢出 Long）。 */
    public static LiteralExpr number(String text) {
        if (text.indexOf('.') >= 0 || text.indexOf('e') >= 0 || text.indexOf('E') >= 0) {
            return doubleValue(Double.parseDouble(text));
        }
        return intValue(Long.parseLong(text));
    }

    public static LiteralExpr string(String v) {
        return new LiteralExpr(Kind.STRING, v);
    }

    public static LiteralExpr bool(boolean v) {
        return new LiteralExpr(Kind.BOOL, v);
    }

    public static LiteralExpr nullValue() {
        return new LiteralExpr(Kind.NULL, null);
    }

    public Kind kind() {
        return kind;
    }

    /** 原始值：Long/Double/String/Boolean/null。 */
    public Object value() {
        return value;
    }

    public boolean isNull() {
        return kind == Kind.NULL;
    }

    public long longValue() {
        return (Long) value;
    }

    public double doubleValue() {
        return (Double) value;
    }

    public String stringValue() {
        return (String) value;
    }

    public boolean boolValue() {
        return (Boolean) value;
    }

    @Override
    public String toString() {
        switch (kind) {
            case STRING:
                return "'" + value + "'";
            case NULL:
                return "NULL";
            case BOOL:
                return (Boolean) value ? "TRUE" : "FALSE";
            default:
                return String.valueOf(value);
        }
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("Literal[").append(kind).append("]=").append(toString()).append('\n');
    }
}
