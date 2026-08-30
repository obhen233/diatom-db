package com.github.obhen233.exec.operator;

import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.TupleSchema;

/**
 * 单行算子：产出恰好一行零列元组（{@code SELECT 1} 无 FROM 的常量投影）。
 * <p>
 * P31：递归 CTE 锚点（如 {@code SELECT 1 AS n}）与常量投影查询无 FROM 子句，
 * 由 Executor 用本算子作为表源，供投影/窗口/聚合表达式在其上求值。
 */
public final class SingleRowOp implements Operator {

    private boolean consumed;

    public SingleRowOp() {
    }

    @Override
    public void open() {
        consumed = false;
    }

    @Override
    public Tuple next() {
        if (consumed) {
            return null;
        }
        consumed = true;
        return Tuple.EMPTY;
    }

    @Override
    public void close() {
    }

    @Override
    public TupleSchema schema() {
        return TupleSchema.empty();
    }
}
