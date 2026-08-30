package com.github.obhen233.exec.operator;

import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.TupleSchema;
import com.github.obhen233.infoschema.InfoSchema;
import com.github.obhen233.type.Schema;

import java.util.ArrayList;
import java.util.List;

/**
 * 信息模式虚拟表扫描算子（P28）：{@code SELECT ... FROM information_schema.xxx} 的行来源。
 * <p>
 * 行由 {@link InfoSchema} 按查询时即时生成（与权威文件/Config 同源），本算子只负责按
 * 虚拟表 schema 逐行产出 Tuple；WHERE/ORDER BY/JOIN 由上层 Volcano 算子处理。
 */
public final class InfoSchemaScanOp implements Operator {

    private final InfoSchema infoSchema;
    private final String table; // 虚拟表本地名（小写）
    private final Schema tableSchema;
    private final TupleSchema schema;

    private List<Object[]> rows;
    private int pos;

    public InfoSchemaScanOp(InfoSchema infoSchema, String table, String alias, Schema tableSchema) {
        this.infoSchema = infoSchema;
        this.table = table;
        this.tableSchema = tableSchema;
        List<TupleSchema.Col> cols = new ArrayList<>(tableSchema.columnCount());
        for (Schema.Column c : tableSchema.columns()) {
            cols.add(new TupleSchema.Col(alias, c.name(), c.type(), c.charset(), c.collation()));
        }
        this.schema = new TupleSchema(cols);
    }

    @Override
    public void open() {
        rows = infoSchema.rows(table);
        pos = 0;
    }

    @Override
    public Tuple next() {
        if (rows == null || pos >= rows.size()) {
            return null;
        }
        return new Tuple(schema, rows.get(pos++));
    }

    @Override
    public void close() {
        rows = null;
    }

    @Override
    public TupleSchema schema() {
        return schema;
    }
}
