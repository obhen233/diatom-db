package com.github.obhen233.exec.operator;

import com.github.obhen233.exec.ExprEvaluator;
import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.TupleSchema;
import com.github.obhen233.exec.Values;
import com.github.obhen233.sql.ast.Expression;

/**
 * 过滤算子：对子算子输出逐行求 WHERE 谓词，仅保留 {@code truthy} 为真的行
 * （NULL/FALSE 丢弃，符合 SQL 三值逻辑）。
 */
public final class FilterOp implements Operator {

    private final Operator child;
    private final Expression predicate;

    public FilterOp(Operator child, Expression predicate) {
        this.child = child;
        this.predicate = predicate;
    }

    @Override
    public void open() {
        child.open();
    }

    @Override
    public Tuple next() {
        Tuple t;
        while ((t = child.next()) != null) {
            if (Values.truthy(ExprEvaluator.eval(predicate, t))) {
                return t;
            }
        }
        return null;
    }

    @Override
    public void close() {
        child.close();
    }

    @Override
    public TupleSchema schema() {
        return child.schema();
    }
}
