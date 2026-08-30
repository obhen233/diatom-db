package com.github.obhen233.exec.operator;

import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.TupleSchema;
import com.github.obhen233.exec.cte.CteTable;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;

import java.util.ArrayList;
import java.util.List;

/**
 * CTE 扫描算子（SQL99 P31）：从物化 {@link CteTable} 读取行 → 按 CTE 列模式输出元组。
 * <p>
 * 递归 CTE 迭代期间，{@code CteTable} 的行集每轮被替换，本算子 open 时读取当前行集快照
 * （每轮重新 open 即可看到最新工作集）。列类型由 CTE 结果类型名映射为 {@link DataType}。
 */
public final class CteScanOp implements Operator {

    private final CteTable cte;
    private final String alias;
    private final TupleSchema schema;

    private List<Object[]> rows;
    private int pos;

    public CteScanOp(CteTable cte, String alias) {
        this.cte = cte;
        this.alias = alias;
        Schema s = cte.toSchema();
        List<TupleSchema.Col> cols = new ArrayList<>(s.columnCount());
        for (Schema.Column c : s.columns()) {
            cols.add(new TupleSchema.Col(alias, c.name(), c.type(), c.charset(), c.collation()));
        }
        this.schema = new TupleSchema(cols);
    }

    @Override
    public void open() {
        rows = cte.rows();
        pos = 0;
    }

    @Override
    public Tuple next() {
        if (pos >= rows.size()) {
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
