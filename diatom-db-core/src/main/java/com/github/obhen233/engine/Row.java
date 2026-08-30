package com.github.obhen233.engine;

/**
 * 行数据：主键 + 若干字段（{@code byte[][]}，非 String，避免大量对象）。
 * <p>
 * 字段值为原始字节（上层按 Schema 编解码）；NULL 用 null 表示（由 {@link RowCodec}
 * 以长度 -1 编码）。可变对象，写入后不应再被外部修改（引擎内共享引用）。
 */
public final class Row {

    private final PK pk;
    private final byte[][] values;

    /** 指定列数构造（字段初始为 null）。 */
    public Row(PK pk, int columnCount) {
        if (pk == null) {
            throw new IllegalArgumentException("pk must be non-null");
        }
        this.pk = pk;
        this.values = new byte[columnCount][];
    }

    /** 由完整字段数组构造。 */
    public Row(PK pk, byte[][] values) {
        if (pk == null) {
            throw new IllegalArgumentException("pk must be non-null");
        }
        this.pk = pk;
        this.values = values == null ? new byte[0][] : values.clone();
    }

    public PK pk() {
        return pk;
    }

    public int size() {
        return values.length;
    }

    /** 取字段值；可为 null（NULL 列）。 */
    public byte[] get(int i) {
        return values[i];
    }

    /** 设置字段值。 */
    public void set(int i, byte[] value) {
        values[i] = value;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("Row(pk=").append(pk).append(", [");
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(values[i] == null ? "null" : values[i].length + "B");
        }
        return sb.append("])").toString();
    }
}
