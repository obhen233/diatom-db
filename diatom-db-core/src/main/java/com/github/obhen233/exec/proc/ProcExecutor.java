package com.github.obhen233.exec.proc;

import com.github.obhen233.exec.Executor;
import com.github.obhen233.exec.ExprEvaluator;
import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.TupleSchema;
import com.github.obhen233.exec.Values;
import com.github.obhen233.sql.ast.BlockStmt;
import com.github.obhen233.sql.ast.CallStmt;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.DeclareStmt;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.IfStmt;
import com.github.obhen233.sql.ast.ProcedureStmt;
import com.github.obhen233.sql.ast.ReturnStmt;
import com.github.obhen233.sql.ast.SetStmt;
import com.github.obhen233.sql.ast.SignalStmt;
import com.github.obhen233.sql.ast.Statement;
import com.github.obhen233.sql.ast.WhileStmt;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * P21 存储过程/存储函数/触发器体解释器（AST 直译执行，非编译）。
 * <p>
 * 每帧持「变量表」（DECLARE 变量 + IN/OUT/INOUT 参数）与「行绑定」（触发器 NEW/OLD）。
 * 变量解析采用 <b>「变量即列」</b>技巧：{@link #buildTuple()} 把行绑定构为限定列
 * （table=NEW/OLD）+ 变量构为未限定列 的元组，使 {@link ExprEvaluator} 在不改动任何
 * 求值逻辑的前提下解析变量引用。普通语句（INSERT/UPDATE/DELETE/SELECT...）委托
 * {@link Executor#execute}，且经 {@link ExprEvaluator#setVariableTuple} 把本帧变量元组
 * 挂为线程回退元组——DML 表达式（VALUES/SET/WHERE）里的变量引用得以解析。
 * <p>
 * 控制流：块内 {@code RETURN} 抛私有 {@link ReturnSignal} 由 {@link #run} 捕获回传；
 * {@code SIGNAL} 抛 {@link SignalException} 沿调用链向顶层传播。嵌套 {@code CALL} 创建
 * 子帧（深度限制），OUT/INOUT 参数在子帧结束后回写到调用帧变量。
 */
public final class ProcExecutor {

    private static final int MAX_ITERATIONS = 1_000_000;
    private static final int MAX_CALL_DEPTH = 64;

    private final Executor executor;
    private final ProcedureManager manager;
    private final int depth;
    private final Map<String, Object> vars = new HashMap<>();
    private final Map<String, Tuple> rows = new HashMap<>(); // 行绑定（触发器 NEW/OLD）
    private final Map<String, Boolean> rowWritable = new HashMap<>(); // 行绑定可写性（OLD/AFTER 只读）

    /** RETURN 值信号：块内 RETURN 经此抛出，{@link #run} 捕获。禁用堆栈跟踪（性能）。 */
    private static final class ReturnSignal extends RuntimeException {
        final Object value;

        ReturnSignal(Object value) {
            super(null, null, false, false);
            this.value = value;
        }
    }

    public ProcExecutor(Executor executor, ProcedureManager manager) {
        this(executor, manager, 0);
    }

    private ProcExecutor(Executor executor, ProcedureManager manager, int depth) {
        if (depth > MAX_CALL_DEPTH) {
            throw new SqlExecException("procedure call depth exceeded " + MAX_CALL_DEPTH);
        }
        this.executor = executor;
        this.manager = manager;
        this.depth = depth;
    }

    /** 绑定过程/函数参数为帧变量（OUT 初始 null，IN/INOUT 用实参值）。 */
    public void bindParams(Procedure proc, Object[] argVals) {
        List<ProcedureStmt.Param> params = proc.params();
        if (argVals.length != params.size()) {
            throw new SqlExecException("procedure " + proc.name() + " expects " + params.size()
                    + " argument(s), got " + argVals.length);
        }
        for (int i = 0; i < params.size(); i++) {
            ProcedureStmt.Param p = params.get(i);
            vars.put(p.name(), p.direction() == ProcedureStmt.Direction.OUT ? null : argVals[i]);
        }
    }

    /** 绑定触发器行（table=NEW/OLD）；供 NEW./OLD. 限定列解析。 */
    public void bindRow(String table, Tuple row) {
        bindRow(table, row, true);
    }

    /** 绑定触发器行（writable=false 时 SET table.col 拒绝——OLD 只读 / AFTER 触发器只读）。 */
    public void bindRow(String table, Tuple row, boolean writable) {
        rows.put(table, row);
        rowWritable.put(table, writable);
    }

    /** 执行过程/函数体；返回 RETURN 值（无 RETURN 执行完返回 null）。 */
    public Object run(Statement body) {
        try {
            exec(body);
            return null;
        } catch (ReturnSignal rs) {
            return rs.value;
        }
    }

    /** 读取帧变量（嵌套 CALL OUT 回写用）。 */
    public Object varValue(String name) {
        return vars.get(name);
    }

    /** 读取行绑定（触发器 NEW/OLD）；触发器修改 NEW 后由执行器回读回写。 */
    public Tuple rowValue(String table) {
        return rows.get(table);
    }

    // ==================== 语句分派 ====================

    private void exec(Statement stmt) {
        if (stmt instanceof BlockStmt) {
            for (Statement s : ((BlockStmt) stmt).statements()) {
                exec(s);
            }
            return;
        }
        if (stmt instanceof DeclareStmt) {
            DeclareStmt d = (DeclareStmt) stmt;
            vars.put(d.var(), d.defaultExpr() == null ? null : eval(d.defaultExpr()));
            return;
        }
        if (stmt instanceof SetStmt) {
            SetStmt s = (SetStmt) stmt;
            if (s.table() != null) {
                // 触发器行绑定列赋值：SET NEW.col = expr / SET OLD.col = expr
                // （BEFORE INSERT/UPDATE 可改 NEW 列后回写；OLD/AFTER 只读在此拦截）
                Tuple row = rows.get(s.table());
                if (row == null) {
                    throw new SqlExecException("no row binding '" + s.table() + "' in this context");
                }
                Boolean w = rowWritable.get(s.table());
                if (w == null || !w) {
                    throw new SqlExecException("cannot modify " + s.table() + " in this trigger (read-only)");
                }
                TupleSchema ts = row.schema();
                int idx = ts.indexOf(s.table(), s.var());
                if (idx < 0) {
                    throw new SqlExecException("unknown column '" + s.var() + "' in " + s.table());
                }
                Object[] vals = row.values().clone();
                vals[idx] = eval(s.value());
                rows.put(s.table(), new Tuple(ts, vals));
            } else {
                vars.put(s.var(), eval(s.value()));
            }
            return;
        }
        if (stmt instanceof IfStmt) {
            for (IfStmt.Branch b : ((IfStmt) stmt).branches()) {
                if (Values.truthy(eval(b.cond()))) {
                    exec(b.body());
                    return;
                }
            }
            if (((IfStmt) stmt).elseBody() != null) {
                exec(((IfStmt) stmt).elseBody());
            }
            return;
        }
        if (stmt instanceof WhileStmt) {
            int iters = 0;
            while (Values.truthy(eval(((WhileStmt) stmt).cond()))) {
                if (++iters > MAX_ITERATIONS) {
                    throw new SqlExecException("WHILE loop exceeded " + MAX_ITERATIONS + " iterations");
                }
                exec(((WhileStmt) stmt).body());
            }
            return;
        }
        if (stmt instanceof CallStmt) {
            execCall((CallStmt) stmt);
            return;
        }
        if (stmt instanceof SignalStmt) {
            SignalStmt s = (SignalStmt) stmt;
            throw new SignalException(s.sqlstate(), s.message());
        }
        if (stmt instanceof ReturnStmt) {
            throw new ReturnSignal(eval(((ReturnStmt) stmt).expr()));
        }
        // 普通语句（SELECT/INSERT/UPDATE/DELETE/DDL/...）：委托执行器，帧变量挂线程回退
        runDelegated(stmt);
    }

    /** 委托普通语句给 Executor；把本帧「变量即列」元组挂为线程回退，供 DML 表达式解析变量。 */
    private void runDelegated(Statement stmt) {
        Tuple prev = ExprEvaluator.variableTuple();
        ExprEvaluator.setVariableTuple(buildTuple());
        try {
            executor.execute(stmt);
        } finally {
            ExprEvaluator.setVariableTuple(prev);
        }
    }

    /** 嵌套 CALL：新帧绑定实参，结束后回写 OUT/INOUT 到本帧变量。 */
    private void execCall(CallStmt stmt) {
        Procedure callee = manager.lookup(ProcedureStmt.Kind.PROCEDURE, stmt.name());
        if (callee == null) {
            throw new SqlExecException("no such procedure: " + stmt.name());
        }
        List<ProcedureStmt.Param> params = callee.params();
        List<Expression> args = stmt.args();
        if (args.size() != params.size()) {
            throw new SqlExecException("procedure " + callee.name() + " expects " + params.size()
                    + " argument(s), got " + args.size());
        }
        Object[] argVals = new Object[args.size()];
        for (int i = 0; i < args.size(); i++) {
            argVals[i] = params.get(i).direction() == ProcedureStmt.Direction.OUT
                    ? null : eval(args.get(i));
        }
        ProcExecutor child = new ProcExecutor(executor, manager, depth + 1);
        child.bindParams(callee, argVals);
        child.run(callee.body());
        // 回写 OUT/INOUT：实参须为未限定变量引用（本帧变量）
        for (int i = 0; i < params.size(); i++) {
            ProcedureStmt.Param p = params.get(i);
            if (p.direction() == ProcedureStmt.Direction.IN) {
                continue;
            }
            Expression outExpr = args.get(i);
            if (outExpr instanceof ColumnRefExpr && ((ColumnRefExpr) outExpr).table() == null) {
                vars.put(((ColumnRefExpr) outExpr).column(), child.varValue(p.name()));
            } else {
                throw new SqlExecException("OUT/INOUT argument " + (i + 1) + " of CALL "
                        + stmt.name() + " must be a variable");
            }
        }
    }

    /** 表达式求值：以「变量即列」元组解析变量/NEW./OLD.。 */
    private Object eval(Expression e) {
        return ExprEvaluator.eval(e, buildTuple(), Collections.<String, Expression>emptyMap());
    }

    /** 构建「变量即列」元组：行绑定（限定列）+ 变量（未限定列）。 */
    Tuple buildTuple() {
        List<TupleSchema.Col> cols = new ArrayList<>();
        List<Object> vals = new ArrayList<>();
        for (Map.Entry<String, Tuple> e : rows.entrySet()) {
            String table = e.getKey();
            TupleSchema s = e.getValue().schema();
            for (int i = 0; i < s.size(); i++) {
                TupleSchema.Col c = s.col(i);
                // 保留列字符集/排序规则：触发器体内 NEW.col 比较按列 collation 生效
                cols.add(new TupleSchema.Col(table, c.column, c.type, c.charset, c.collation));
                vals.add(e.getValue().get(i));
            }
        }
        for (Map.Entry<String, Object> e : vars.entrySet()) {
            cols.add(new TupleSchema.Col(null, e.getKey(), null));
            vals.add(e.getValue());
        }
        return new Tuple(new TupleSchema(cols), vals.toArray(new Object[0]));
    }
}
