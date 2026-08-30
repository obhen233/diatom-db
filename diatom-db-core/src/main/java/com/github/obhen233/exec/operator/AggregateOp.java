package com.github.obhen233.exec.operator;

import com.github.obhen233.exec.ExprEvaluator;
import com.github.obhen233.exec.Functions;
import com.github.obhen233.exec.Projection;
import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.TupleSchema;
import com.github.obhen233.exec.Values;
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
import com.github.obhen233.sql.ast.LiteralExpr;
import com.github.obhen233.sql.ast.StarExpr;
import com.github.obhen233.sql.ast.UnaryExpr;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.collation.Collation;
import com.github.obhen233.type.collation.Collations;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 聚合算子：{@code SELECT [GROUP BY ...] [HAVING ...]}。
 * <p>
 * 无 GROUP BY 时输出单行（P8 子集）：对 SELECT 项中的聚合函数（COUNT/SUM/AVG/MIN/MAX）
 * 逐行累计。非聚合项仅允许常量（字面量/不引用列的表达式）；列引用直接引用（非聚合内）报错，
 * 对齐「column must appear in an aggregate function」语义。
 * <p>
 * 有 GROUP BY 时（#38 F1）按分组键哈希分组，每组输出一行；SELECT 项可引用分组键列
 * （在组代表行上求值）与聚合函数；分组键外的裸列引用报错。HAVING 在分组后过滤
 * （可含聚合，亦可引用分组键列）。
 */
public final class AggregateOp implements Operator {

    private final Operator child;
    private final List<Projection.Item> items;
    private final List<Expression> groupBy; // #38 F1：空 = 单行聚合
    private final Expression having;        // #38 F1：可为 null
    private final TupleSchema schema;

    private Tuple singleResult;      // 单行聚合结果
    private List<Tuple> groupRows;   // 分组聚合结果
    private int resultIdx;
    private boolean done;

    public AggregateOp(Operator child, List<Projection.Item> items) {
        this(child, items, Collections.<Expression>emptyList(), null);
    }

    /** #38 F1：分组聚合构造；{@code groupBy} 非空时按键分组，{@code having} 分组后过滤。 */
    public AggregateOp(Operator child, List<Projection.Item> items, List<Expression> groupBy,
                       Expression having) {
        this.child = child;
        this.items = items;
        this.groupBy = groupBy == null ? Collections.<Expression>emptyList() : groupBy;
        this.having = having;
        List<TupleSchema.Col> cols = new ArrayList<>(items.size());
        for (Projection.Item it : items) {
            cols.add(new TupleSchema.Col(null, it.name, null));
        }
        this.schema = new TupleSchema(cols);
    }

    @Override
    public void open() {
        child.open();
        TupleSchema childSchema = child.schema();
        if (groupBy.isEmpty()) {
            openSingleRow(childSchema);
        } else {
            openGroupBy(childSchema);
        }
        done = false;
    }

    /** 无 GROUP BY：全量单行聚合（既有 P8 语义）；#38 F1 HAVING 存在时过滤唯一组（可含聚合/常量）。 */
    private void openSingleRow(TupleSchema childSchema) {
        List<Accumulator> accs = new ArrayList<>(items.size());
        for (Projection.Item it : items) {
            // 无分组键：聚合调用外的裸列引用一律非法（对齐「must appear in an aggregate function」），
            // 否则重写后会在空元组上求值报「unknown column」
            validateNonAggColumns(it.expr, Collections.<String>emptySet());
            accs.add(buildAccumulator(it.expr, childSchema));
        }
        // HAVING 无 GROUP BY：聚合外裸列引用非法（空分组键集即报错），含聚合经代表行求值
        ItemEval havingEval = having == null
                ? null : new ItemEval(having, childSchema, Collections.<String>emptySet());
        Tuple t;
        while ((t = child.next()) != null) {
            for (Accumulator a : accs) {
                a.accumulate(t);
            }
            if (havingEval != null) {
                havingEval.accumulate(t);
            }
        }
        child.close();
        if (havingEval != null && !Values.truthy(havingEval.finish(Tuple.EMPTY))) {
            singleResult = null; // HAVING 过滤掉唯一组 → 0 行
            return;
        }
        Object[] out = new Object[items.size()];
        for (int i = 0; i < accs.size(); i++) {
            out[i] = accs.get(i).finish();
        }
        singleResult = new Tuple(schema, out);
    }

    /** 有 GROUP BY：哈希分组，每组独立代表行 + 逐项累加器（聚合按组累计），收尾按 HAVING 过滤后输出。 */
    private void openGroupBy(TupleSchema childSchema) {
        Set<String> keyCols = collectGroupKeyColumns(groupBy);
        Collation[] keyColls = new Collation[groupBy.size()];
        for (int i = 0; i < groupBy.size(); i++) {
            keyColls[i] = argCollation(groupBy.get(i), childSchema);
        }
        Map<GroupKey, GroupState> groups = new LinkedHashMap<>();
        Tuple t;
        while ((t = child.next()) != null) {
            Object[] key = new Object[groupBy.size()];
            for (int i = 0; i < groupBy.size(); i++) {
                key[i] = ExprEvaluator.eval(groupBy.get(i), t);
            }
            GroupKey gk = new GroupKey(key, keyColls);
            GroupState gs = groups.get(gk);
            if (gs == null) {
                // 新组：建独立累加器（聚合从 0 起算），代表行取首行快照
                gs = new GroupState(childSchema, schema, items, keyCols, having, t.values());
                groups.put(gk, gs);
            }
            gs.accumulate(t);
        }
        child.close();
        List<Tuple> rows = new ArrayList<>(groups.size());
        for (GroupState gs : groups.values()) {
            Tuple row = gs.finish();
            if (row != null) {
                rows.add(row);
            }
        }
        this.groupRows = rows;
        this.resultIdx = 0;
    }

    @Override
    public Tuple next() {
        if (done) {
            return null;
        }
        if (groupBy.isEmpty()) {
            done = true;
            return singleResult;
        }
        if (resultIdx >= groupRows.size()) {
            done = true;
            return null;
        }
        return groupRows.get(resultIdx++);
    }

    @Override
    public void close() {
        singleResult = null;
        groupRows = null;
        child.close();
    }

    @Override
    public TupleSchema schema() {
        return schema;
    }

    // ==================== 分组键 ====================

    /** 分组键列集合（来自 GROUP BY 表达式中引用的列，裸列名 + 限定列名双键）。 */
    private static Set<String> collectGroupKeyColumns(List<Expression> groupBy) {
        Set<String> cols = new java.util.HashSet<>();
        for (Expression e : groupBy) {
            collectColumns(e, cols);
        }
        return cols;
    }

    private static void collectColumns(Expression e, Set<String> out) {
        if (e instanceof ColumnRefExpr) {
            ColumnRefExpr c = (ColumnRefExpr) e;
            out.add(c.column().toLowerCase(Locale.ROOT));
            if (c.table() != null) {
                out.add((c.table() + "." + c.column()).toLowerCase(Locale.ROOT));
            }
            return;
        }
        if (e instanceof FuncCallExpr) {
            for (Expression a : ((FuncCallExpr) e).args()) {
                collectColumns(a, out);
            }
        } else if (e instanceof BinaryExpr) {
            collectColumns(((BinaryExpr) e).left(), out);
            collectColumns(((BinaryExpr) e).right(), out);
        } else if (e instanceof UnaryExpr) {
            collectColumns(((UnaryExpr) e).operand(), out);
        } else if (e instanceof LikeExpr) {
            LikeExpr l = (LikeExpr) e;
            collectColumns(l.left(), out);
            collectColumns(l.right(), out);
        } else if (e instanceof CastExpr) {
            collectColumns(((CastExpr) e).source(), out);
        } else if (e instanceof ConvertExpr) {
            collectColumns(((ConvertExpr) e).source(), out);
        } else if (e instanceof BetweenExpr) {
            BetweenExpr b = (BetweenExpr) e;
            collectColumns(b.value(), out);
            collectColumns(b.low(), out);
            collectColumns(b.high(), out);
        } else if (e instanceof IsExpr) {
            collectColumns(((IsExpr) e).operand(), out);
        } else if (e instanceof InExpr) {
            InExpr in = (InExpr) e;
            collectColumns(in.value(), out);
            if (!in.isSubquery()) {
                for (Expression item : in.list()) {
                    collectColumns(item, out);
                }
            }
        } else if (e instanceof CaseExpr) {
            CaseExpr c = (CaseExpr) e;
            if (c.base() != null) {
                collectColumns(c.base(), out);
            }
            for (CaseExpr.When w : c.whens()) {
                collectColumns(w.when(), out);
                collectColumns(w.then(), out);
            }
            if (c.elseExpr() != null) {
                collectColumns(c.elseExpr(), out);
            }
        }
    }

    /** 校验投影/HAVING 表达式中聚合调用外的裸列引用都是分组键列。 */
    private static void validateNonAggColumns(Expression e, Set<String> keyCols) {
        if (e instanceof FuncCallExpr) {
            FuncCallExpr f = (FuncCallExpr) e;
            if (isAggregateName(f.name())) {
                return; // 聚合参数内的列按整组计算，无需是分组键
            }
            for (Expression a : f.args()) {
                validateNonAggColumns(a, keyCols);
            }
            return;
        }
        if (e instanceof ColumnRefExpr) {
            ColumnRefExpr c = (ColumnRefExpr) e;
            if (!isGroupKeyCol(c, keyCols)) {
                // 无 GROUP BY（空键集，单行聚合）保持旧报错文案「must appear in an aggregate function」
                if (keyCols.isEmpty()) {
                    throw new SqlExecException("column '" + c.column()
                            + "' must appear in an aggregate function");
                }
                throw new SqlExecException("column '" + c.column()
                        + "' must appear in GROUP BY clause or be used in an aggregate function");
            }
            return;
        }
        if (e instanceof BinaryExpr) {
            BinaryExpr b = (BinaryExpr) e;
            validateNonAggColumns(b.left(), keyCols);
            validateNonAggColumns(b.right(), keyCols);
        } else if (e instanceof UnaryExpr) {
            validateNonAggColumns(((UnaryExpr) e).operand(), keyCols);
        } else if (e instanceof LikeExpr) {
            LikeExpr l = (LikeExpr) e;
            validateNonAggColumns(l.left(), keyCols);
            validateNonAggColumns(l.right(), keyCols);
        } else if (e instanceof CastExpr) {
            validateNonAggColumns(((CastExpr) e).source(), keyCols);
        } else if (e instanceof ConvertExpr) {
            validateNonAggColumns(((ConvertExpr) e).source(), keyCols);
        } else if (e instanceof BetweenExpr) {
            BetweenExpr b = (BetweenExpr) e;
            validateNonAggColumns(b.value(), keyCols);
            validateNonAggColumns(b.low(), keyCols);
            validateNonAggColumns(b.high(), keyCols);
        } else if (e instanceof IsExpr) {
            validateNonAggColumns(((IsExpr) e).operand(), keyCols);
        } else if (e instanceof InExpr) {
            InExpr in = (InExpr) e;
            validateNonAggColumns(in.value(), keyCols);
            if (!in.isSubquery()) {
                for (Expression item : in.list()) {
                    validateNonAggColumns(item, keyCols);
                }
            }
        } else if (e instanceof CaseExpr) {
            CaseExpr c = (CaseExpr) e;
            if (c.base() != null) {
                validateNonAggColumns(c.base(), keyCols);
            }
            for (CaseExpr.When w : c.whens()) {
                validateNonAggColumns(w.when(), keyCols);
                validateNonAggColumns(w.then(), keyCols);
            }
            if (c.elseExpr() != null) {
                validateNonAggColumns(c.elseExpr(), keyCols);
            }
        }
    }

    private static boolean isGroupKeyCol(ColumnRefExpr c, Set<String> keyCols) {
        if (keyCols.contains(c.column().toLowerCase(Locale.ROOT))) {
            return true;
        }
        return c.table() != null
                && keyCols.contains((c.table() + "." + c.column()).toLowerCase(Locale.ROOT));
    }

    /** 表达式是否引用任何列。 */
    private static boolean referencesColumn(Expression e) {
        if (e instanceof ColumnRefExpr) {
            return true;
        }
        if (e instanceof FuncCallExpr) {
            for (Expression a : ((FuncCallExpr) e).args()) {
                if (referencesColumn(a)) {
                    return true;
                }
            }
            return false;
        }
        if (e instanceof BinaryExpr) {
            return referencesColumn(((BinaryExpr) e).left()) || referencesColumn(((BinaryExpr) e).right());
        }
        if (e instanceof UnaryExpr) {
            return referencesColumn(((UnaryExpr) e).operand());
        }
        if (e instanceof LikeExpr) {
            LikeExpr l = (LikeExpr) e;
            return referencesColumn(l.left()) || referencesColumn(l.right());
        }
        if (e instanceof CastExpr) {
            return referencesColumn(((CastExpr) e).source());
        }
        if (e instanceof ConvertExpr) {
            return referencesColumn(((ConvertExpr) e).source());
        }
        if (e instanceof BetweenExpr) {
            BetweenExpr b = (BetweenExpr) e;
            return referencesColumn(b.value()) || referencesColumn(b.low()) || referencesColumn(b.high());
        }
        if (e instanceof IsExpr) {
            return referencesColumn(((IsExpr) e).operand());
        }
        if (e instanceof InExpr) {
            InExpr in = (InExpr) e;
            if (referencesColumn(in.value())) {
                return true;
            }
            if (!in.isSubquery()) {
                for (Expression item : in.list()) {
                    if (referencesColumn(item)) {
                        return true;
                    }
                }
            }
            return false;
        }
        if (e instanceof CaseExpr) {
            CaseExpr c = (CaseExpr) e;
            if (c.base() != null && referencesColumn(c.base())) {
                return true;
            }
            for (CaseExpr.When w : c.whens()) {
                if (referencesColumn(w.when()) || referencesColumn(w.then())) {
                    return true;
                }
            }
            return c.elseExpr() != null && referencesColumn(c.elseExpr());
        }
        return false; // Literal/Star/NextValueFor/WindowCall/Exists
    }

    /** 分组键（数值跨类型归一化判等，同行判等语义；按各键 collation 哈希）。 */
    private static final class GroupKey {
        private final Object[] values;
        private final Collation[] collations;

        GroupKey(Object[] values, Collation[] collations) {
            this.values = values;
            this.collations = collations;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof GroupKey)) {
                return false;
            }
            GroupKey k = (GroupKey) o;
            for (int i = 0; i < values.length; i++) {
                if (!Values.keyEquals(values[i], k.values[i], collations[i])) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public int hashCode() {
            int h = 1;
            for (int i = 0; i < values.length; i++) {
                h = 31 * h + Values.keyHash(values[i], collations[i]);
            }
            return h;
        }
    }

    /**
     * 组状态：代表行（首行快照，供分组键列表达式求值）+ 本组独立的投影/HAVING 累加器
     * （聚合按组累计，不同组互不干扰）。
     */
    private static final class GroupState {
        final Tuple rep;
        final List<ItemEval> evals;
        final ItemEval havingEval;
        private final TupleSchema outSchema;

        GroupState(TupleSchema childSchema, TupleSchema outSchema, List<Projection.Item> items,
                   Set<String> keyCols, Expression having, Object[] firstValues) {
            // 克隆首行值——子算子可能复用 Tuple，快照保证分组键列求值安全
            this.rep = new Tuple(childSchema, firstValues.clone());
            this.outSchema = outSchema;
            List<ItemEval> es = new ArrayList<>(items.size());
            for (Projection.Item it : items) {
                es.add(new ItemEval(it.expr, childSchema, keyCols));
            }
            this.evals = es;
            this.havingEval = having == null ? null : new ItemEval(having, childSchema, keyCols);
        }

        void accumulate(Tuple t) {
            for (ItemEval e : evals) {
                e.accumulate(t);
            }
            if (havingEval != null) {
                havingEval.accumulate(t);
            }
        }

        /** 输出本组行；HAVING 过滤掉本组时返回 null。 */
        Tuple finish() {
            if (havingEval != null && !Values.truthy(havingEval.finish(rep))) {
                return null;
            }
            Object[] out = new Object[evals.size()];
            for (int i = 0; i < evals.size(); i++) {
                out[i] = evals.get(i).finish(rep);
            }
            return new Tuple(outSchema, out);
        }
    }

    /**
     * 分组查询的投影/HAVING 项求值器：
     * <ul>
     *   <li>纯常量 → 固定值（不累计）；</li>
     *   <li>引用分组键列（非聚合）→ 组代表行求值；</li>
     *   <li>含聚合 → 逐行累计子聚合，收尾把聚合替换为结果字面量后在代表行上求值。</li>
     * </ul>
     */
    private static final class ItemEval {
        private final Expression expr;
        private final boolean constant;
        private final Object constantValue;
        private final AggExpr tree; // 含聚合时非 null

        ItemEval(Expression expr, TupleSchema schema, Set<String> keyCols) {
            this.expr = expr;
            validateNonAggColumns(expr, keyCols); // 聚合参数外的列必须是分组键
            if (Functions.containsAggregate(expr)) {
                this.tree = new AggExpr(expr, schema);
                this.constant = false;
                this.constantValue = null;
            } else if (referencesColumn(expr)) {
                this.tree = null;
                this.constant = false;
                this.constantValue = null;
            } else {
                this.tree = null;
                this.constant = true;
                this.constantValue = ExprEvaluator.eval(expr, Tuple.EMPTY);
            }
        }

        void accumulate(Tuple t) {
            if (tree != null) {
                tree.accumulate(t);
            }
        }

        Object finish(Tuple rep) {
            if (constant) {
                return constantValue;
            }
            if (tree != null) {
                IdentityHashMap<Expression, Expression> results = new IdentityHashMap<>();
                Object[] vs = tree.finishValues();
                for (int i = 0; i < tree.aggs.size(); i++) {
                    results.put(tree.aggs.get(i), toLiteral(vs[i]));
                }
                return ExprEvaluator.eval(tree.rewrite(expr, results), rep);
            }
            return ExprEvaluator.eval(expr, rep);
        }
    }

    /**
     * 聚合表达式树分析（#38 F1 抽取，单行聚合与分组聚合共用）：收集表达式中的聚合调用，
     * 建对应累加器；收尾可把聚合调用替换为结果字面量后重建树（不改原树）。
     * 递归覆盖与 {@link Functions#containsAggregate} 一致（含 Between/Is/IN 列表/CASE）；
     * IN 子查询 / EXISTS 视为叶子（自身作用域）。
     */
    private static final class AggExpr {
        final List<FuncCallExpr> aggs = new ArrayList<>();
        final List<Accumulator> accs = new ArrayList<>();

        AggExpr(Expression e, TupleSchema schema) {
            collect(e, schema);
        }

        private void collect(Expression e, TupleSchema schema) {
            if (e instanceof FuncCallExpr) {
                FuncCallExpr f = (FuncCallExpr) e;
                if (isAggregateName(f.name())) {
                    aggs.add(f);
                    accs.add(buildAccumulator(f, schema));
                    return; // 参数由子累加器逐行求值，不再降入
                }
                for (Expression a : f.args()) {
                    collect(a, schema);
                }
                return;
            }
            if (e instanceof BinaryExpr) {
                BinaryExpr b = (BinaryExpr) e;
                collect(b.left(), schema);
                collect(b.right(), schema);
            } else if (e instanceof UnaryExpr) {
                collect(((UnaryExpr) e).operand(), schema);
            } else if (e instanceof LikeExpr) {
                LikeExpr l = (LikeExpr) e;
                collect(l.left(), schema);
                collect(l.right(), schema);
            } else if (e instanceof CastExpr) {
                collect(((CastExpr) e).source(), schema);
            } else if (e instanceof ConvertExpr) {
                collect(((ConvertExpr) e).source(), schema);
            } else if (e instanceof BetweenExpr) {
                BetweenExpr b = (BetweenExpr) e;
                collect(b.value(), schema);
                collect(b.low(), schema);
                collect(b.high(), schema);
            } else if (e instanceof IsExpr) {
                collect(((IsExpr) e).operand(), schema);
            } else if (e instanceof InExpr) {
                InExpr in = (InExpr) e;
                collect(in.value(), schema);
                if (!in.isSubquery()) {
                    for (Expression item : in.list()) {
                        collect(item, schema);
                    }
                }
            } else if (e instanceof CaseExpr) {
                CaseExpr c = (CaseExpr) e;
                if (c.base() != null) {
                    collect(c.base(), schema);
                }
                for (CaseExpr.When w : c.whens()) {
                    collect(w.when(), schema);
                    collect(w.then(), schema);
                }
                if (c.elseExpr() != null) {
                    collect(c.elseExpr(), schema);
                }
            }
            // ColumnRef/Literal/Star/NextValueFor/WindowCall/Exists：无聚合可收
        }

        void accumulate(Tuple t) {
            for (int i = 0; i < accs.size(); i++) {
                accs.get(i).accumulate(t);
            }
        }

        Object[] finishValues() {
            Object[] vs = new Object[aggs.size()];
            for (int i = 0; i < aggs.size(); i++) {
                vs[i] = accs.get(i).finish();
            }
            return vs;
        }

        /** 聚合调用 → 结果字面量；其余节点按原结构重建（不改动原树）。 */
        Expression rewrite(Expression e, IdentityHashMap<Expression, Expression> results) {
            Expression r = results.get(e);
            if (r != null) {
                return r;
            }
            if (e instanceof BinaryExpr) {
                BinaryExpr b = (BinaryExpr) e;
                return new BinaryExpr(b.op(), rewrite(b.left(), results), rewrite(b.right(), results));
            }
            if (e instanceof UnaryExpr) {
                UnaryExpr u = (UnaryExpr) e;
                return new UnaryExpr(u.op(), rewrite(u.operand(), results));
            }
            if (e instanceof LikeExpr) {
                LikeExpr l = (LikeExpr) e;
                return new LikeExpr(rewrite(l.left(), results), rewrite(l.right(), results),
                        l.negated(), l.caseInsensitive());
            }
            if (e instanceof CastExpr) {
                CastExpr c = (CastExpr) e;
                return new CastExpr(rewrite(c.source(), results), c.type(), c.length(), c.charset());
            }
            if (e instanceof ConvertExpr) {
                ConvertExpr c = (ConvertExpr) e;
                return new ConvertExpr(rewrite(c.source(), results), c.charset());
            }
            if (e instanceof FuncCallExpr) {
                FuncCallExpr f = (FuncCallExpr) e;
                List<Expression> args = new ArrayList<>(f.args().size());
                for (Expression a : f.args()) {
                    args.add(rewrite(a, results));
                }
                return new FuncCallExpr(f.name(), args);
            }
            if (e instanceof BetweenExpr) {
                BetweenExpr b = (BetweenExpr) e;
                return new BetweenExpr(rewrite(b.value(), results), rewrite(b.low(), results),
                        rewrite(b.high(), results), b.negated());
            }
            if (e instanceof IsExpr) {
                IsExpr is = (IsExpr) e;
                return new IsExpr(rewrite(is.operand(), results), is.kind(), is.negated());
            }
            if (e instanceof InExpr) {
                InExpr in = (InExpr) e;
                if (in.isSubquery()) {
                    return in; // 子查询属自身作用域，不重写
                }
                List<Expression> items = new ArrayList<>(in.list().size());
                for (Expression item : in.list()) {
                    items.add(rewrite(item, results));
                }
                return new InExpr(rewrite(in.value(), results), items, in.negated());
            }
            if (e instanceof CaseExpr) {
                CaseExpr c = (CaseExpr) e;
                List<CaseExpr.When> whens = new ArrayList<>(c.whens().size());
                for (CaseExpr.When w : c.whens()) {
                    whens.add(new CaseExpr.When(rewrite(w.when(), results), rewrite(w.then(), results)));
                }
                Expression base = c.base() == null ? null : rewrite(c.base(), results);
                Expression el = c.elseExpr() == null ? null : rewrite(c.elseExpr(), results);
                return new CaseExpr(base, whens, el);
            }
            return e; // ColumnRef/Literal/Star/NextValueFor/WindowCall/Exists
        }
    }

    private static Accumulator buildAccumulator(Expression expr, TupleSchema schema) {
        if (expr instanceof FuncCallExpr) {
            FuncCallExpr f = (FuncCallExpr) expr;
            String name = f.name().toUpperCase(Locale.ROOT);
            switch (name) {
                case "COUNT":
                    return f.args().size() == 1 && f.args().get(0) instanceof StarExpr
                            ? new CountAcc(null) : new CountAcc(f.args().get(0));
                case "SUM":
                    requireAggArg(f);
                    return new SumAcc(f.args().get(0));
                case "AVG":
                    requireAggArg(f);
                    return new AvgAcc(f.args().get(0));
                case "MIN":
                    requireAggArg(f);
                    return new MinMaxAcc(f.args().get(0), true, argCollation(f.args().get(0), schema));
                case "MAX":
                    requireAggArg(f);
                    return new MinMaxAcc(f.args().get(0), false, argCollation(f.args().get(0), schema));
                default:
                    throw new SqlExecException("unknown aggregate function: " + name);
            }
        }
        if (expr instanceof ColumnRefExpr) {
            throw new SqlExecException("column '" + ((ColumnRefExpr) expr).column()
                    + "' must appear in an aggregate function");
        }
        if (expr instanceof StarExpr) {
            throw new SqlExecException("'*' is only valid inside COUNT(*)");
        }
        if (expr instanceof LiteralExpr) {
            // 常量：无需逐行累计
            return new ConstantAcc(ExprEvaluator.eval(expr, Tuple.EMPTY));
        }
        if (Functions.containsAggregate(expr)) {
            // #24 B6：复合表达式含聚合（1+COUNT(*) / ABS(SUM(x))）——逐行累计子聚合，
            // 结束时替换为字面量后求值外层表达式
            return new ComplexAcc(expr, schema);
        }
        // 其它表达式：按常量求值（引用列会在空元组上解析报错）
        return new ConstantAcc(ExprEvaluator.eval(expr, Tuple.EMPTY));
    }

    private static void requireAggArg(FuncCallExpr f) {
        if (f.args().size() != 1) {
            throw new SqlExecException(f.name() + " expects 1 argument");
        }
    }

    /** 聚合参数列排序规则（P14）：列引用 → 来源列 collation；否则默认二进制。 */
    private static Collation argCollation(Expression e, TupleSchema schema) {
        if (e instanceof ColumnRefExpr) {
            ColumnRefExpr ref = (ColumnRefExpr) e;
            int idx = ref.table() != null ? schema.indexOf(ref.table(), ref.column())
                    : schema.indexOfColumn(ref.column());
            if (idx >= 0) {
                return schema.col(idx).collation;
            }
        }
        return Collations.binary(CharsetCodec.DEFAULT_CHARSET);
    }

    private static boolean isAggregateName(String name) {
        String n = name.toUpperCase(Locale.ROOT);
        return n.equals("COUNT") || n.equals("SUM") || n.equals("AVG")
                || n.equals("MIN") || n.equals("MAX");
    }

    private static Expression toLiteral(Object v) {
        if (v == null) {
            return LiteralExpr.nullValue();
        }
        if (v instanceof Long) {
            return LiteralExpr.intValue((Long) v);
        }
        if (v instanceof Double) {
            return LiteralExpr.doubleValue((Double) v);
        }
        if (v instanceof String) {
            return LiteralExpr.string((String) v);
        }
        if (v instanceof Boolean) {
            return LiteralExpr.bool((Boolean) v);
        }
        return LiteralExpr.string(String.valueOf(v));
    }

    // ==================== 累加器 ====================

    private abstract static class Accumulator {
        abstract void accumulate(Tuple t);

        abstract Object finish();
    }

    /** COUNT(*)/COUNT(col)：计数全部行或非 NULL 值。 */
    private static final class CountAcc extends Accumulator {
        private final Expression arg; // null = COUNT(*)
        private long count;

        CountAcc(Expression arg) {
            this.arg = arg;
        }

        @Override
        void accumulate(Tuple t) {
            if (arg == null) {
                count++;
            } else if (ExprEvaluator.eval(arg, t) != null) {
                count++;
            }
        }

        @Override
        Object finish() {
            return count;
        }
    }

    /** SUM(col)：整数累加保持 Long，出现浮点转 Double；空表/全 NULL 返回 null（对齐 MySQL）。 */
    private static final class SumAcc extends Accumulator {
        private final Expression arg;
        private long sumL;
        private double sumD;
        private boolean hasDouble;
        private boolean hasValue;

        SumAcc(Expression arg) {
            this.arg = arg;
        }

        @Override
        void accumulate(Tuple t) {
            Object v = ExprEvaluator.eval(arg, t);
            if (v == null) {
                return;
            }
            hasValue = true;
            if (v instanceof Double) {
                hasDouble = true;
                sumD += (Double) v;
            } else if (v instanceof Long) {
                // #27 B15：长整型溢出检测（Math.addExact），报规范错误而非静默回绕
                sumL = checkedAddExact(sumL, (Long) v);
            } else {
                // #27 B15：非 Long/Double（Boolean/数值字符串）经 asLong 归一化；
                // 非数值（如 VARCHAR 列的文本）抛干净 SqlExecException，替代裸 ClassCastException
                long n;
                try {
                    n = Values.asLong(v);
                } catch (NumberFormatException e) {
                    throw new SqlExecException("invalid operand for SUM: " + Values.display(v), e);
                }
                sumL = checkedAddExact(sumL, n);
            }
        }

        @Override
        Object finish() {
            // 注意：不能写成 hasDouble ? sumD + sumL : sumL——三元两侧为 double/long，
            // 整体提升为 double，整数和也会被宽化成 Double。
            if (!hasValue) {
                return null; // #27 B4：空表/全 NULL 的 SUM 为 NULL，非 0
            }
            if (hasDouble) {
                return sumD + sumL;
            }
            return sumL;
        }

        private static long checkedAddExact(long a, long b) {
            try {
                return Math.addExact(a, b);
            } catch (ArithmeticException e) {
                throw new SqlExecException("SUM overflow: " + e.getMessage(), e);
            }
        }
    }

    /** AVG(col)：均值（Double）；无有效值返回 null。 */
    private static final class AvgAcc extends Accumulator {
        private final Expression arg;
        private long count;
        private double sum;

        AvgAcc(Expression arg) {
            this.arg = arg;
        }

        @Override
        void accumulate(Tuple t) {
            Object v = ExprEvaluator.eval(arg, t);
            if (v == null) {
                return;
            }
            count++;
            sum += Values.toDouble(v);
        }

        @Override
        Object finish() {
            return count == 0 ? null : sum / count;
        }
    }

    /** MIN/MAX(col)：按比较语义保留极值（P14 按参数列 collation）；无有效值返回 null。 */
    private static final class MinMaxAcc extends Accumulator {
        private final Expression arg;
        private final boolean min;
        private final Collation collation;
        private Object best;

        MinMaxAcc(Expression arg, boolean min, Collation collation) {
            this.arg = arg;
            this.min = min;
            this.collation = collation;
        }

        @Override
        void accumulate(Tuple t) {
            Object v = ExprEvaluator.eval(arg, t);
            if (v == null) {
                return;
            }
            if (best == null) {
                best = v;
            } else {
                int c = Values.compare(v, best, collation);
                if ((min && c < 0) || (!min && c > 0)) {
                    best = v;
                }
            }
        }

        @Override
        Object finish() {
            return best;
        }
    }

    /**
     * 复合表达式含聚合（#24 B6）：如 {@code 1+COUNT(*)}、{@code SUM(x)+AVG(y)}、
     * {@code ABS(SUM(x))}。逐行累计各聚合子表达式，结束时把每个聚合调用替换为
     * 结果字面量，再对重写后的表达式求值（元组为空——聚合结果已内联）。
     * <p>
     * 聚合调用参数内的列不在此处解析（由子累加器逐行求值）；聚合外裸列引用报
     * 「must appear in an aggregate function」。
     */
    private static final class ComplexAcc extends Accumulator {
        private final Expression expr;
        private final AggExpr tree;
        private final IdentityHashMap<Expression, Expression> results = new IdentityHashMap<>();

        ComplexAcc(Expression expr, TupleSchema schema) {
            this.expr = expr;
            this.tree = new AggExpr(expr, schema);
        }

        @Override
        void accumulate(Tuple t) {
            tree.accumulate(t);
        }

        @Override
        Object finish() {
            Object[] vs = tree.finishValues();
            for (int i = 0; i < tree.aggs.size(); i++) {
                results.put(tree.aggs.get(i), toLiteral(vs[i]));
            }
            return ExprEvaluator.eval(tree.rewrite(expr, results), Tuple.EMPTY);
        }
    }

    /** 常量项（非聚合）：固定值。 */
    private static final class ConstantAcc extends Accumulator {
        private final Object value;

        ConstantAcc(Object value) {
            this.value = value;
        }

        @Override
        void accumulate(Tuple t) {
        }

        @Override
        Object finish() {
            return value;
        }
    }
}
