package com.github.obhen233.exec.operator;

import com.github.obhen233.exec.ExprEvaluator;
import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.TupleSchema;
import com.github.obhen233.exec.Values;
import com.github.obhen233.sql.ast.Expression;

import java.util.ArrayList;
import java.util.List;

/**
 * 嵌套循环连接算子：外层逐行，内层全表（右表在打开时物化）。
 * <p>
 * ON 为空 = 交叉连接（逗号连接）；ON 非空 = 逐组合求值，仅保留为真的行。
 * 通用（支持任意 ON 表达式），由 {@code Executor} 在 ON 为简单等值时才改用哈希连接。
 */
public final class NestedLoopJoinOp implements Operator {

    private final Operator left;
    private final Operator right;
    private final Expression on; // null → 交叉连接
    private final TupleSchema schema;

    private List<Tuple> rightRows;
    private Tuple leftRow;
    private int rightIdx;

    public NestedLoopJoinOp(Operator left, Operator right, Expression on) {
        this.left = left;
        this.right = right;
        this.on = on;
        this.schema = TupleSchema.concat(left.schema(), right.schema());
    }

    @Override
    public void open() {
        left.open();
        right.open();
        rightRows = new ArrayList<>();
        Tuple t;
        while ((t = right.next()) != null) {
            rightRows.add(t);
        }
        right.close();
        leftRow = null;
    }

    @Override
    public Tuple next() {
        while (true) {
            if (leftRow == null) {
                leftRow = left.next();
                if (leftRow == null) {
                    return null;
                }
                rightIdx = 0;
            }
            if (rightIdx >= rightRows.size()) {
                leftRow = null; // 内层耗尽，取下一外层行
                continue;
            }
            Tuple rr = rightRows.get(rightIdx++);
            Tuple combined = combine(leftRow, rr);
            if (on == null || Values.truthy(ExprEvaluator.eval(on, combined))) {
                return combined;
            }
        }
    }

    @Override
    public void close() {
        left.close();
        right.close();
        rightRows = null;
    }

    @Override
    public TupleSchema schema() {
        return schema;
    }

    private Tuple combine(Tuple l, Tuple r) {
        Object[] vals = new Object[l.size() + r.size()];
        System.arraycopy(l.values(), 0, vals, 0, l.size());
        System.arraycopy(r.values(), 0, vals, l.size(), r.size());
        return new Tuple(schema, vals); // 连接行无来源 Row
    }
}
