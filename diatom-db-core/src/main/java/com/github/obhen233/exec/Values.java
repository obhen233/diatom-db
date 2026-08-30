package com.github.obhen233.exec;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.sql.TokenType;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.collation.Collation;

import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.Locale;

/**
 * 执行期值的工具集：列值解码/编码、类型强制转换、比较、算术、SQL 三值逻辑、显示格式化。
 * <p>
 * 规范化值类型：{@code Long}（INT/BIGINT）、{@code Double}（FLOAT/DOUBLE）、
 * {@code String}（VARCHAR）、{@code byte[]}（VARBINARY）、{@code Boolean}（布尔字面量）、
 * {@code null}（NULL）。所有算术/比较先把数值统一为 Long/Double，避免类型碎片。
 */
public final class Values {

    private Values() {
    }

    // ==================== 列值编解码 ====================

    /** 解码列原始字节 → 规范化值；null 字节返回 null。 */
    public static Object decode(DataType type, byte[] data, Charset charset) {
        if (data == null) {
            return null;
        }
        switch (type) {
            case INT:
                return (long) ByteUtil.bytesToInt(data, 0);
            case BIGINT:
                return ByteUtil.bytesToLong(data, 0);
            case FLOAT:
                return (double) ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER).getFloat();
            case DOUBLE:
                return ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER).getDouble();
            case VARCHAR:
                return CharsetCodec.decode(data, charset);
            case VARBINARY:
                return data;
            default:
                throw new SqlExecException("unsupported column type: " + type);
        }
    }

    /** 规范化值 → 列原始字节（按目标列类型强制转换）；null 返回 null。 */
    public static byte[] encode(DataType type, Object value, Charset charset) {
        if (value == null) {
            return null;
        }
        switch (type) {
            case INT: {
                // #43：INT 越界抛错而非静默环绕（对齐 MySQL STRICT）；点查/索引探测路径 catch 回退扫描
                long lv = coerceLong(value);
                if (lv < Integer.MIN_VALUE || lv > Integer.MAX_VALUE) {
                    throw new SqlExecException("integer out of range: " + lv);
                }
                return ByteUtil.intToBytes((int) lv);
            }
            case BIGINT:
                return ByteUtil.longToBytes(coerceLong(value));
            case FLOAT:
                return ByteBuffer.allocate(4).order(ByteUtil.DEFAULT_ORDER)
                        .putFloat((float) coerceDouble(value)).array();
            case DOUBLE:
                return ByteBuffer.allocate(8).order(ByteUtil.DEFAULT_ORDER)
                        .putDouble(coerceDouble(value)).array();
            case VARCHAR:
                if (value instanceof String) {
                    return CharsetCodec.encode((String) value, charset);
                }
                if (value instanceof byte[]) {
                    return CharsetCodec.decode((byte[]) value, charset).getBytes(charset);
                }
                return CharsetCodec.encode(String.valueOf(value), charset);
            case VARBINARY:
                if (value instanceof byte[]) {
                    return (byte[]) value;
                }
                throw new SqlExecException("cannot store " + display(value) + " as VARBINARY");
            default:
                throw new SqlExecException("unsupported column type: " + type);
        }
    }

    /** 强制转换为 long（INT/BIGINT 目标）。 */
    private static long coerceLong(Object v) {
        if (v instanceof Long) {
            return (Long) v;
        }
        if (v instanceof Double) {
            return ((Double) v).longValue();
        }
        if (v instanceof Boolean) {
            return (Boolean) v ? 1 : 0;
        }
        if (v instanceof String) {
            String s = ((String) v).trim();
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException e) {
                return (long) Double.parseDouble(s);
            }
        }
        throw new SqlExecException("cannot coerce " + display(v) + " to a number");
    }

    /** 强制转换为 double（FLOAT/DOUBLE 目标）。 */
    private static double coerceDouble(Object v) {
        if (v instanceof Long) {
            return (Long) v;
        }
        if (v instanceof Double) {
            return (Double) v;
        }
        if (v instanceof Boolean) {
            return (Boolean) v ? 1 : 0;
        }
        if (v instanceof String) {
            return Double.parseDouble(((String) v).trim());
        }
        throw new SqlExecException("cannot coerce " + display(v) + " to a number");
    }

    // ==================== 比较 ====================

    /**
     * 按列排序规则比较两个规范化值（P14）。二进制 collation → 既有 2 参 {@link #compare}（零改动语义）；
     * 非二进制 collation 仅 String/混合类型走 collation 比较，数值/字节数组/布尔仍走原路径。
     */
    public static int compare(Object a, Object b, Collation col) {
        if (col.isBinary() || a == null || b == null) {
            return compare(a, b);
        }
        if (a instanceof Number && b instanceof Number) {
            return compare(a, b);
        }
        if (a instanceof byte[] && b instanceof byte[]) {
            return compare(a, b);
        }
        if (a instanceof Boolean && b instanceof Boolean) {
            return compare(a, b);
        }
        // String 与 Number 混合：数值化提升（对齐 MySQL 隐式转换），避免字典序错误结果
        if ((a instanceof String && b instanceof Number) || (a instanceof Number && b instanceof String)) {
            return compareMixed(a, b);
        }
        return col.compare(String.valueOf(a), String.valueOf(b));
    }

    /** 按列排序规则的三值比较结果（P14；任一侧 null → null）。 */
    public static Object compare3(TokenType op, Object a, Object b, Collation col) {
        if (a == null || b == null) {
            return null;
        }
        int c = compare(a, b, col);
        switch (op) {
            case EQ:
                return c == 0;
            case NEQ:
                return c != 0;
            case LT:
                return c < 0;
            case GT:
                return c > 0;
            case LE:
                return c <= 0;
            case GE:
                return c >= 0;
            default:
                throw new SqlExecException("not a comparison operator: " + op);
        }
    }

    /** 按列排序规则的值相等（P14；二进制 → 既有 {@link #equals}）。 */
    public static boolean equals(Object a, Object b, Collation col) {
        if (col.isBinary() || a == null || b == null) {
            return equals(a, b);
        }
        if (a instanceof Number && b instanceof Number) {
            return compare(a, b) == 0;
        }
        if (a instanceof byte[] && b instanceof byte[]) {
            return Arrays.equals((byte[]) a, (byte[]) b);
        }
        if (a instanceof String && b instanceof String) {
            return col.equals((String) a, (String) b);
        }
        return a.equals(b);
    }

    /** 按列排序规则的哈希连接键相等（P14）。 */
    public static boolean keyEquals(Object a, Object b, Collation col) {
        if (col.isBinary() || a == null || b == null) {
            return keyEquals(a, b);
        }
        if (a instanceof String && b instanceof String) {
            return col.equals((String) a, (String) b);
        }
        return keyEquals(a, b);
    }

    /** 按列排序规则的哈希连接键哈希（P14；与 {@link #keyEquals(Object, Object, Collation)} 一致）。 */
    public static int keyHash(Object a, Collation col) {
        if (a instanceof String && !col.isBinary()) {
            String s = (String) a;
            Double d = tryParseNumber(s);
            if (d != null) {
                // #40：数值化字符串与数值键同哈希（对齐 keyEquals 的混合数值化提升），否则 _ci 下
                // keyEquals("5",5L)=true 而 keyHash("5")≠keyHash(5L) → 哈希桶错位漏行。
                if (d == Math.rint(d) && !Double.isInfinite(d)
                        && Math.abs(d) < (double) Long.MAX_VALUE) {
                    return Long.hashCode((long) (double) d);
                }
                return Double.hashCode(d);
            }
            return col.hashCode(s);
        }
        return keyHash(a);
    }

    /** 比较两个规范化值；null 视为最小（升序时排最前）。 */
    public static int compare(Object a, Object b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return -1;
        }
        if (b == null) {
            return 1;
        }
        if (a instanceof Number && b instanceof Number) {
            if (a instanceof Double || b instanceof Double) {
                return Double.compare(toDouble(a), toDouble(b));
            }
            return Long.compare(((Number) a).longValue(), ((Number) b).longValue());
        }
        if (a instanceof byte[] && b instanceof byte[]) {
            return unsignedBytesCompare((byte[]) a, (byte[]) b);
        }
        if (a instanceof Boolean && b instanceof Boolean) {
            return ((Boolean) a ? 1 : 0) - ((Boolean) b ? 1 : 0);
        }
        // String 与 Number 混合：字符串可解析为数值 → 数值化提升（对齐 MySQL 隐式转换）
        if ((a instanceof String && b instanceof Number) || (a instanceof Number && b instanceof String)) {
            return compareMixed(a, b);
        }
        // 其余混合类型：退化为字符串比较（如 String vs byte[]）
        return String.valueOf(a).compareTo(String.valueOf(b));
    }

    /** 尝试把字符串解析为数值；非数值返回 null。 */
    private static Double tryParseNumber(String s) {
        String t = s.trim();
        if (t.isEmpty()) {
            return null;
        }
        try {
            return Double.parseDouble(t);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * String 与 Number 的混合比较：字符串可解析为数值时按数值比较（{@code '10' < 2} 为假、
     * {@code '50' < 100} 为真），否则字典序回退。
     */
    private static int compareMixed(Object a, Object b) {
        Number num = (a instanceof Number) ? (Number) a : (Number) b;
        String s = (a instanceof String) ? (String) a : (String) b;
        Double d = tryParseNumber(s);
        if (d == null) {
            return String.valueOf(a).compareTo(String.valueOf(b));
        }
        return compare(num, d);
    }

    /** 值相等（DISTINCT/哈希连接用）：null 与数值跨类型按比较语义判定。 */
    public static boolean equals(Object a, Object b) {
        if (a == null && b == null) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        if (a instanceof Number && b instanceof Number) {
            return compare(a, b) == 0;
        }
        if (a instanceof byte[] && b instanceof byte[]) {
            return Arrays.equals((byte[]) a, (byte[]) b);
        }
        if (a instanceof String || b instanceof String) {
            return compare(a, b) == 0; // 与 compare 语义一致（含 String vs Number 数值化提升）
        }
        return a.equals(b);
    }

    private static int unsignedBytesCompare(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = a[i] & 0xFF;
            int y = b[i] & 0xFF;
            if (x != y) {
                return x < y ? -1 : 1;
            }
        }
        return Integer.compare(a.length, b.length);
    }

    // ==================== 算术 ====================

    public static Object add(Object a, Object b) {
        return arith(a, b, TokenType.PLUS);
    }

    public static Object sub(Object a, Object b) {
        return arith(a, b, TokenType.MINUS);
    }

    public static Object mul(Object a, Object b) {
        return arith(a, b, TokenType.STAR);
    }

    public static Object div(Object a, Object b) {
        if (a == null || b == null) {
            return null;
        }
        double x = toDouble(a);
        double y = toDouble(b);
        if (y == 0) {
            return null; // MySQL 除零 → NULL
        }
        return x / y;
    }

    public static Object negate(Object a) {
        if (a == null) {
            return null;
        }
        if (a instanceof Double) {
            return -(Double) a;
        }
        if (a instanceof Long) {
            return -(Long) a;
        }
        return -toDouble(a);
    }

    public static Object abs(Object a) {
        if (a == null) {
            return null;
        }
        if (a instanceof Long) {
            return Math.abs((Long) a);
        }
        return Math.abs(toDouble(a));
    }

    public static Object round(Object a) {
        if (a == null) {
            return null;
        }
        if (a instanceof Long) {
            return a;
        }
        return (double) Math.round(toDouble(a));
    }

    private static Object arith(Object a, Object b, TokenType op) {
        if (a == null || b == null) {
            return null;
        }
        if (a instanceof Double || b instanceof Double) {
            double x = toDouble(a);
            double y = toDouble(b);
            switch (op) {
                case PLUS:
                    return x + y;
                case MINUS:
                    return x - y;
                case STAR:
                    return x * y;
                default:
                    throw new SqlExecException("unsupported arithmetic op: " + op);
            }
        }
        long x = toLong(a);
        long y = toLong(b);
        switch (op) {
            case PLUS:
                return x + y;
            case MINUS:
                return x - y;
            case STAR:
                return x * y;
            default:
                throw new SqlExecException("unsupported arithmetic op: " + op);
        }
    }

    /** 强制转换为 long（CAST(... AS INT/BIGINT) 用）；与列目标编码同语义。 */
    public static long asLong(Object v) {
        return coerceLong(v);
    }

    /** 强制转换为 double（CAST(... AS FLOAT/DOUBLE) 用）；与列目标编码同语义。 */
    public static double asDouble(Object v) {
        return coerceDouble(v);
    }

    /** 数值强制转换（供函数库等复用）；非数值抛错。 */
    public static double toDouble(Object v) {
        if (v instanceof Double) {
            return (Double) v;
        }
        if (v instanceof Long) {
            return (Long) v;
        }
        throw new SqlExecException("non-numeric operand: " + display(v));
    }

    private static long toLong(Object v) {
        if (v instanceof Long) {
            return (Long) v;
        }
        if (v instanceof Double) {
            return ((Double) v).longValue();
        }
        throw new SqlExecException("non-integer operand: " + display(v));
    }

    // ==================== 三值逻辑 ====================

    /** WHERE 保留判定：仅 TRUE 保留（NULL/FALSE 都丢弃）。 */
    public static boolean truthy(Object v) {
        return v instanceof Boolean && (Boolean) v;
    }

    /** AND（SQL 三值逻辑）：任一 FALSE → FALSE；否则有 NULL → NULL；否则 TRUE。 */
    public static Boolean and3(Object a, Object b) {
        if (isFalse(a) || isFalse(b)) {
            return Boolean.FALSE;
        }
        if (a == null || b == null) {
            return null;
        }
        return Boolean.TRUE;
    }

    /** OR（SQL 三值逻辑）：任一 TRUE → TRUE；否则有 NULL → NULL；否则 FALSE。 */
    public static Boolean or3(Object a, Object b) {
        if (isTrue(a) || isTrue(b)) {
            return Boolean.TRUE;
        }
        if (a == null || b == null) {
            return null;
        }
        return Boolean.FALSE;
    }

    /** NOT（SQL 三值逻辑）：NULL → NULL。 */
    public static Boolean not3(Object a) {
        if (a == null) {
            return null;
        }
        return !isTrue(a);
    }

    /** 比较运算结果：任一操作数 NULL → NULL，否则布尔结果。 */
    public static Object compare3(TokenType op, Object a, Object b) {
        if (a == null || b == null) {
            return null;
        }
        int c = compare(a, b);
        switch (op) {
            case EQ:
                return c == 0;
            case NEQ:
                return c != 0;
            case LT:
                return c < 0;
            case GT:
                return c > 0;
            case LE:
                return c <= 0;
            case GE:
                return c >= 0;
            default:
                throw new SqlExecException("not a comparison operator: " + op);
        }
    }

    /** B1-2：是否为 SQL TRUE（仅 {@code Boolean.TRUE}）；非 Boolean/null 均不算。 */
    public static boolean isTrue(Object v) {
        return v instanceof Boolean && (Boolean) v;
    }

    /** B1-2：是否为 SQL FALSE（仅 {@code Boolean.FALSE}）；非 Boolean/null 均不算。 */
    public static boolean isFalse(Object v) {
        return v instanceof Boolean && !(Boolean) v;
    }

    // ==================== 哈希（Hash Join） ====================

    /** 哈希连接键相等：数值跨类型、字节数组按内容判定。 */
    public static boolean keyEquals(Object a, Object b) {
        return equals(a, b);
    }

    /** 哈希连接键哈希：与 {@link #keyEquals} 一致（数值规范化后再取哈希）。 */
    public static int keyHash(Object a) {
        if (a == null) {
            return 0;
        }
        if (a instanceof Long) {
            return Long.hashCode((Long) a);
        }
        if (a instanceof Double) {
            double d = (Double) a;
            if (d == Math.rint(d) && !Double.isInfinite(d)) {
                return Long.hashCode((long) d); // 与整型键同哈希（1 与 1.0 等价）
            }
            return Double.hashCode(d);
        }
        if (a instanceof byte[]) {
            return Arrays.hashCode((byte[]) a);
        }
        if (a instanceof String) {
            Double d = tryParseNumber((String) a);
            if (d != null && d == Math.rint(d) && !Double.isInfinite(d)
                    && Math.abs(d) < (double) Long.MAX_VALUE) {
                return Long.hashCode((long) (double) d); // 与整型/整数字符串键同哈希
            }
            if (d != null) {
                return Double.hashCode(d); // 与浮点键同哈希
            }
            return a.hashCode();
        }
        return a.hashCode();
    }

    // ==================== 显示 ====================

    /** 值 → 显示文本（QueryResult 渲染用）。 */
    public static String display(Object v) {
        if (v == null) {
            return "NULL";
        }
        if (v instanceof Double) {
            double d = (Double) v;
            if (d == Math.rint(d) && !Double.isInfinite(d) && Math.abs(d) < 1e15) {
                return Long.toString((long) d);
            }
            return Double.toString(d);
        }
        if (v instanceof byte[]) {
            StringBuilder sb = new StringBuilder("0x");
            for (byte b : (byte[]) v) {
                String h = Integer.toHexString(b & 0xFF);
                if (h.length() == 1) {
                    sb.append('0');
                }
                sb.append(h);
            }
            return sb.toString();
        }
        return String.valueOf(v);
    }

    /** 布尔值转小写文本（供函数等复用）。 */
    public static String toUpperName(Object v) {
        return v == null ? null : String.valueOf(v).toUpperCase(Locale.ROOT);
    }
}
