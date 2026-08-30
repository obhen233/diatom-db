package com.github.obhen233.exec.operator;

import com.github.obhen233.exec.ExprEvaluator;
import com.github.obhen233.exec.Projection;
import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.TupleSchema;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 投影算子：对子算子逐行求值 SELECT 项表达式 → 输出元组。
 * <p>
 * 星号已由 Executor 展开为具体列引用，故此处只做逐项求值。
 * 输出模式各列 {@code table=null}（计算列），仅供结果消费方取列名。
 */
public final class ProjectOp implements Operator {

    private final Operator child;
    private final List<Projection.Item> items;
    private final TupleSchema outSchema;

    public ProjectOp(Operator child, List<Projection.Item> items) {
        this.child = child;
        this.items = Collections.unmodifiableList(new ArrayList<>(items));
        List<TupleSchema.Col> cols = new ArrayList<>(items.size());
        for (Projection.Item it : items) {
            cols.add(new TupleSchema.Col(null, it.name, null));
        }
        this.outSchema = new TupleSchema(cols);
    }

    @Override
    public void open() {
        child.open();
    }

    @Override
    public Tuple next() {
        Tuple src = child.next();
        if (src == null) {
            return null;
        }
        Object[] out = new Object[items.size()];
        for (int i = 0; i < items.size(); i++) {
            out[i] = ExprEvaluator.eval(items.get(i).expr, src);
        }
        return new Tuple(outSchema, out);
    }

    @Override
    public void close() {
        child.close();
    }

    @Override
    public TupleSchema schema() {
        return outSchema;
    }

    public List<Projection.Item> items() {
        return items;
    }
}
