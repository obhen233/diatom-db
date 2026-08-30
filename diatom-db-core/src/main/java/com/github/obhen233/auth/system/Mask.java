package com.github.obhen233.auth.system;

import java.util.Locale;
import java.util.Objects;

/**
 * 列脱敏规则（P13）：{@code CREATE MASK ON t(col) AS FULL|PARTIAL|HASH}。
 * <p>
 * 在投影阶段替换返回列值，不改底层存储：
 * {@link Type#FULL}=统一替换为 {@code ***}；{@link Type#PARTIAL}=保留首 3 尾 4 字符中间 {@code ****}
 * （短串整体掩掉）；{@link Type#HASH}=SHA-256 十六进制。
 */
public final class Mask {

    /** 掩码类型。 */
    public enum Type { FULL, PARTIAL, HASH }

    private final String table;  // 规范化小写
    private final String column; // 规范化小写
    private final Type type;

    public Mask(String table, String column, Type type) {
        if (table == null || table.isEmpty() || column == null || column.isEmpty() || type == null) {
            throw new IllegalArgumentException("table, column and type must be non-null");
        }
        this.table = table.toLowerCase(Locale.ROOT);
        this.column = column.toLowerCase(Locale.ROOT);
        this.type = type;
    }

    public String table() {
        return table;
    }

    public String column() {
        return column;
    }

    public Type type() {
        return type;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Mask)) {
            return false;
        }
        Mask m = (Mask) o;
        return table.equals(m.table) && column.equals(m.column) && type == m.type;
    }

    @Override
    public int hashCode() {
        return Objects.hash(table, column, type);
    }

    @Override
    public String toString() {
        return "Mask[" + table + "(" + column + ") AS " + type + "]";
    }
}
