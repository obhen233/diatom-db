package com.github.obhen233.exec;

import com.github.obhen233.sql.ast.BetweenExpr;
import com.github.obhen233.sql.ast.BinaryExpr;
import com.github.obhen233.sql.ast.CaseExpr;
import com.github.obhen233.sql.ast.CastExpr;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.ConvertExpr;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.FuncCallExpr;
import com.github.obhen233.sql.ast.InExpr;
import com.github.obhen233.sql.ast.IsExpr;
import com.github.obhen233.sql.ast.LikeExpr;
import com.github.obhen233.sql.ast.UnaryExpr;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 标量函数入口（P31 起委托 {@link FunctionRegistry}，原 P8 最小集并入注册表）。
 * <p>
 * 聚合函数（COUNT/SUM/AVG/MIN/MAX）不在此处，由
 * {@link com.github.obhen233.exec.operator.AggregateOp} 处理。
 */
public final class Functions {

    private Functions() {
    }

    /** 聚合函数名（大小写不敏感）。 */
    static final Set<String> AGGREGATE_NAMES = new HashSet<>(
            Arrays.asList("COUNT", "SUM", "AVG", "MIN", "MAX"));

    /**
     * 表达式树中是否含聚合调用（#24 B6）：递归检查嵌套在算术/比较/逻辑/标量函数等
     * 表达式内部任意层的聚合函数（如 {@code 1+COUNT(*)}、{@code ABS(SUM(x))}）。
     * 窗口调用按独立路径处理，不降入。
     */
    public static boolean containsAggregate(Expression e) {
        if (e instanceof FuncCallExpr) {
            FuncCallExpr f = (FuncCallExpr) e;
            if (AGGREGATE_NAMES.contains(f.name().toUpperCase(Locale.ROOT))) {
                return true;
            }
            for (Expression a : f.args()) {
                if (containsAggregate(a)) {
                    return true;
                }
            }
            return false;
        }
        if (e instanceof BinaryExpr) {
            BinaryExpr b = (BinaryExpr) e;
            return containsAggregate(b.left()) || containsAggregate(b.right());
        }
        if (e instanceof UnaryExpr) {
            return containsAggregate(((UnaryExpr) e).operand());
        }
        if (e instanceof LikeExpr) {
            LikeExpr l = (LikeExpr) e;
            return containsAggregate(l.left()) || containsAggregate(l.right());
        }
        if (e instanceof CastExpr) {
            return containsAggregate(((CastExpr) e).source());
        }
        if (e instanceof ConvertExpr) {
            return containsAggregate(((ConvertExpr) e).source());
        }
        if (e instanceof BetweenExpr) {
            BetweenExpr b = (BetweenExpr) e;
            return containsAggregate(b.value()) || containsAggregate(b.low()) || containsAggregate(b.high());
        }
        if (e instanceof IsExpr) {
            return containsAggregate(((IsExpr) e).operand());
        }
        if (e instanceof InExpr) {
            InExpr in = (InExpr) e;
            if (containsAggregate(in.value())) {
                return true;
            }
            for (Expression item : in.list()) {
                if (containsAggregate(item)) {
                    return true;
                }
            }
            return false; // IN 子查询内聚合属其自身作用域，由子查询执行器处理
        }
        if (e instanceof CaseExpr) {
            CaseExpr c = (CaseExpr) e;
            if (c.base() != null && containsAggregate(c.base())) {
                return true;
            }
            for (CaseExpr.When w : c.whens()) {
                if (containsAggregate(w.when()) || containsAggregate(w.then())) {
                    return true;
                }
            }
            return c.elseExpr() != null && containsAggregate(c.elseExpr());
        }
        return false; // ColumnRef/Literal/Star/NextValueFor/WindowCall/Exists
    }

    /** 标量函数求值：委托 {@link FunctionRegistry}（未知函数抛 SqlExecException）。 */
    public static Object eval(FuncCallExpr f, Tuple tuple, Map<String, Expression> aliases) {
        return FunctionRegistry.eval(f, tuple, aliases);
    }
}
