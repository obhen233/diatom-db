package com.github.obhen233.exec;

import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;

/**
 * 执行元组：一行已解码的列值（{@code Long}/{@code Double}/{@code String}/{@code byte[]}/{@code Boolean}/{@code null}）。
 * <p>
 * 附带来源 {@link Row}（单表扫描时非 null，供 UPDATE/DELETE 取原主键与未改动列的原始字节；
 * Join/计算行则为 null）。所有值经 {@link Values} 规范化后存入，数值统一为 Long/Double。
 */
public final class Tuple {

    private final TupleSchema schema;
    private final Object[] values;
    private final Row row; // 可为 null（Join/投影行）

    public Tuple(TupleSchema schema, Object[] values) {
        this(schema, values, null);
    }

    public Tuple(TupleSchema schema, Object[] values, Row row) {
        if (schema == null || values == null) {
            throw new IllegalArgumentException("schema and values must be non-null");
        }
        this.schema = schema;
        this.values = values.clone();
        this.row = row;
    }

    public TupleSchema schema() {
        return schema;
    }

    public Object get(int i) {
        return values[i];
    }

    public Object[] values() {
        return values;
    }

    /** 来源行；可为 null。 */
    public Row row() {
        return row;
    }

    /** 来源行主键；无来源行返回 null。 */
    public PK pk() {
        return row == null ? null : row.pk();
    }

    public int size() {
        return values.length;
    }

    /** 常量空元组（无列；INSERT 表达式求值用）。 */
    public static final Tuple EMPTY = new Tuple(TupleSchema.empty(), new Object[0], null);

    @Override
    public String toString() {
        return "Tuple" + java.util.Arrays.toString(values);
    }
}
