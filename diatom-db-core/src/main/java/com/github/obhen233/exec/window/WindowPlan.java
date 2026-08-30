package com.github.obhen233.exec.window;

import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.sql.TokenType;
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
import com.github.obhen233.sql.ast.SelectStmt;
import com.github.obhen233.sql.ast.StarExpr;
import com.github.obhen233.sql.ast.UnaryExpr;
import com.github.obhen233.sql.ast.WindowCallExpr;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 窗口调用收集与改写（SQL99 P31）：扫描 SELECT 投影与 ORDER BY 表达式，
 * 把每个 {@link WindowCallExpr} 注册为 {@code __winN} 列并改写为同名列引用，
 * 供 Executor 在源算子后插入 {@link com.github.obhen233.exec.operator.WindowOp}。
 * <p>
 * 规则：窗口函数不得出现在 WHERE（其值在过滤后才可知）；同一查询不得混用普通聚合
 * 与窗口函数（GROUP BY 聚合后再开窗属更广语义，本版拒绝以保正确）。
 */
public final class WindowPlan {

    private final List<WindowCallExpr> calls = new ArrayList<>();

    public List<WindowCallExpr> calls() {
        return calls;
    }

    /** 改写投影表达式列表（每个表达式返回改写后新实例）。 */
    public List<Expression> rewrite(List<Expression> exprs) {
        List<Expression> out = new ArrayList<>(exprs.size());
        for (Expression e : exprs) {
            out.add(rewriteExpr(e));
        }
        return out;
    }

    /** 改写 ORDER BY 项列表（表达式被改写为 {@code __winN} 列引用）。 */
    public List<SelectStmt.OrderItem> rewriteOrder(List<SelectStmt.OrderItem> items) {
        List<SelectStmt.OrderItem> out = new ArrayList<>(items.size());
        for (SelectStmt.OrderItem it : items) {
            out.add(new SelectStmt.OrderItem(rewriteExpr(it.expr()), it.desc()));
        }
        return out;
    }

    /** WHERE 中是否含窗口函数（禁止）。 */
    public static boolean containsWindow(Expression e) {
        if (e instanceof WindowCallExpr) {
            return true;
        }
        if (e instanceof BinaryExpr) {
            BinaryExpr b = (BinaryExpr) e;
            return containsWindow(b.left()) || containsWindow(b.right());
        }
        if (e instanceof UnaryExpr) {
            return containsWindow(((UnaryExpr) e).operand());
        }
        if (e instanceof FuncCallExpr) {
            for (Expression a : ((FuncCallExpr) e).args()) {
                if (containsWindow(a)) {
                    return true;
                }
            }
        }
        if (e instanceof CastExpr) {
            return containsWindow(((CastExpr) e).source());
        }
        if (e instanceof ConvertExpr) {
            return containsWindow(((ConvertExpr) e).source());
        }
        if (e instanceof LikeExpr) {
            LikeExpr l = (LikeExpr) e;
            return containsWindow(l.left()) || containsWindow(l.right());
        }
        if (e instanceof BetweenExpr) {
            BetweenExpr b = (BetweenExpr) e;
            return containsWindow(b.value()) || containsWindow(b.low()) || containsWindow(b.high());
        }
        if (e instanceof IsExpr) {
            return containsWindow(((IsExpr) e).operand());
        }
        if (e instanceof InExpr) {
            InExpr in = (InExpr) e;
            if (containsWindow(in.value())) {
                return true;
            }
            for (Expression item : in.list()) {
                if (containsWindow(item)) {
                    return true;
                }
            }
            return false; // 子查询内窗口函数属其自身作用域
        }
        if (e instanceof CaseExpr) {
            CaseExpr c = (CaseExpr) e;
            if (c.base() != null && containsWindow(c.base())) {
                return true;
            }
            for (CaseExpr.When w : c.whens()) {
                if (containsWindow(w.when()) || containsWindow(w.then())) {
                    return true;
                }
            }
            return c.elseExpr() != null && containsWindow(c.elseExpr());
        }
        return false;
    }

    /** 表达式中是否含普通聚合函数（用于「混用」校验）。 */
    public static boolean containsAggregate(Expression e) {
        if (e instanceof FuncCallExpr) {
            FuncCallExpr f = (FuncCallExpr) e;
            String n = f.name().toUpperCase(Locale.ROOT);
            if (n.equals("COUNT") || n.equals("SUM") || n.equals("AVG")
                    || n.equals("MIN") || n.equals("MAX")) {
                return true;
            }
            for (Expression a : f.args()) {
                if (containsAggregate(a)) {
                    return true;
                }
            }
        }
        if (e instanceof WindowCallExpr) {
            return false; // 窗口函数参数不递归（参数中聚合属非法嵌套，由执行期报错）
        }
        if (e instanceof BinaryExpr) {
            BinaryExpr b = (BinaryExpr) e;
            return containsAggregate(b.left()) || containsAggregate(b.right());
        }
        if (e instanceof UnaryExpr) {
            return containsAggregate(((UnaryExpr) e).operand());
        }
        if (e instanceof CastExpr) {
            return containsAggregate(((CastExpr) e).source());
        }
        if (e instanceof ConvertExpr) {
            return containsAggregate(((ConvertExpr) e).source());
        }
        if (e instanceof LikeExpr) {
            LikeExpr l = (LikeExpr) e;
            return containsAggregate(l.left()) || containsAggregate(l.right());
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
            return false; // 子查询内聚合属其自身作用域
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
        return false;
    }

    /** 校验投影/ORDER BY 全部表达式的窗口约束；返回是否含窗口调用。 */
    public boolean validateAndRewrite(List<Expression> exprs, List<SelectStmt.OrderItem> orderBy) {
        boolean hasWindow = false;
        boolean hasAggregate = false;
        for (Expression e : exprs) {
            if (containsWindow(e)) {
                hasWindow = true;
            }
            if (containsAggregate(e)) {
                hasAggregate = true;
            }
        }
        for (SelectStmt.OrderItem it : orderBy) {
            if (containsWindow(it.expr())) {
                hasWindow = true;
            }
            if (containsAggregate(it.expr())) {
                hasAggregate = true;
            }
        }
        if (hasWindow && hasAggregate) {
            throw new SqlExecException(
                    "cannot mix window functions with aggregate functions in one query");
        }
        return hasWindow;
    }

    private Expression rewriteExpr(Expression e) {
        if (e instanceof WindowCallExpr) {
            WindowCallExpr w = (WindowCallExpr) e;
            int idx = calls.size();
            calls.add(w);
            return new ColumnRefExpr(null, "__win" + idx);
        }
        if (e instanceof BinaryExpr) {
            BinaryExpr b = (BinaryExpr) e;
            return new BinaryExpr(b.op(), rewriteExpr(b.left()), rewriteExpr(b.right()));
        }
        if (e instanceof UnaryExpr) {
            UnaryExpr u = (UnaryExpr) e;
            return new UnaryExpr(u.op(), rewriteExpr(u.operand()));
        }
        if (e instanceof FuncCallExpr) {
            FuncCallExpr f = (FuncCallExpr) e;
            List<Expression> args = new ArrayList<>(f.args().size());
            for (Expression a : f.args()) {
                args.add(rewriteExpr(a));
            }
            return new FuncCallExpr(f.name(), args);
        }
        if (e instanceof CastExpr) {
            CastExpr c = (CastExpr) e;
            return new CastExpr(rewriteExpr(c.source()), c.type(), c.length(), c.charset());
        }
        if (e instanceof ConvertExpr) {
            ConvertExpr c = (ConvertExpr) e;
            return new ConvertExpr(rewriteExpr(c.source()), c.charset());
        }
        if (e instanceof LikeExpr) {
            LikeExpr l = (LikeExpr) e;
            return new LikeExpr(rewriteExpr(l.left()), rewriteExpr(l.right()), l.negated());
        }
        if (e instanceof BetweenExpr) {
            BetweenExpr b = (BetweenExpr) e;
            return new BetweenExpr(rewriteExpr(b.value()), rewriteExpr(b.low()), rewriteExpr(b.high()),
                    b.negated());
        }
        if (e instanceof IsExpr) {
            IsExpr is = (IsExpr) e;
            return new IsExpr(rewriteExpr(is.operand()), is.kind(), is.negated());
        }
        if (e instanceof InExpr) {
            InExpr in = (InExpr) e;
            if (in.isSubquery()) {
                return in; // 子查询内窗口函数属其自身作用域，不改写
            }
            List<Expression> items = new ArrayList<>(in.list().size());
            for (Expression item : in.list()) {
                items.add(rewriteExpr(item));
            }
            return new InExpr(rewriteExpr(in.value()), items, in.negated());
        }
        if (e instanceof CaseExpr) {
            CaseExpr c = (CaseExpr) e;
            List<CaseExpr.When> whens = new ArrayList<>(c.whens().size());
            for (CaseExpr.When w : c.whens()) {
                whens.add(new CaseExpr.When(rewriteExpr(w.when()), rewriteExpr(w.then())));
            }
            Expression elseE = c.elseExpr() != null ? rewriteExpr(c.elseExpr()) : null;
            return new CaseExpr(c.base() != null ? rewriteExpr(c.base()) : null, whens, elseE);
        }
        // 叶子：ColumnRefExpr / LiteralExpr / StarExpr / NextValueForExpr / ExistsExpr
        return e;
    }
}
