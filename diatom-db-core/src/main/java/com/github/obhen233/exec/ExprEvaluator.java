package com.github.obhen233.exec;

import com.github.obhen233.sql.TokenType;
import com.github.obhen233.sql.ast.BetweenExpr;
import com.github.obhen233.sql.ast.BinaryExpr;
import com.github.obhen233.sql.ast.CaseExpr;
import com.github.obhen233.sql.ast.CastExpr;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.ConvertExpr;
import com.github.obhen233.sql.ast.ExistsExpr;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.FuncCallExpr;
import com.github.obhen233.sql.ast.InExpr;
import com.github.obhen233.sql.ast.IsExpr;
import com.github.obhen233.sql.ast.LikeExpr;
import com.github.obhen233.sql.ast.LiteralExpr;
import com.github.obhen233.sql.ast.NextValueForExpr;
import com.github.obhen233.sql.ast.SelectStmt;
import com.github.obhen233.sql.ast.StarExpr;
import com.github.obhen233.sql.ast.UnaryExpr;
import com.github.obhen233.sql.ast.WindowCallExpr;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.collation.Collation;
import com.github.obhen233.type.collation.Collations;

import java.nio.charset.Charset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 表达式求值器：AST {@link Expression} → 规范化值（见 {@link Values}），
 * 在三值元组（{@link Tuple}）上求值。
 * <p>
 * 支持：字面量、列引用（限定/未限定，歧义报错）、一元（NOT/±）、二元
 * （AND/OR 三值逻辑、比较、算术）、标量函数（{@link Functions}）。
 * {@code aliases} 用于 ORDER BY 引用 SELECT 别名（别名 → 其表达式）。
 */
public final class ExprEvaluator {

    private ExprEvaluator() {
    }

    /**
     * #47 外层元组栈（线程绑定）：栈底 = 过程/触发器「变量即列」元组（ProcExecutor 委托普通
     * 语句前置入，替换整栈），其上 = 逐层子查询相关的外层行（{@link #pushOuter}/{@link #popOuter}）。
     * {@code eval} 列引用回退从栈顶向下逐层解析 → 支持多层相关（S2 引用最外层 S0 列），且
     * 过程变量在子查询内也可解析。非过程、非子查询上下文为空（行为不变）。
     */
    private static final ThreadLocal<Deque<Tuple>> OUTER_TUPLES = new ThreadLocal<>();

    /** 当前线程变量回退元组 = 栈底（过程/触发器帧；无则 null）。 */
    public static Tuple variableTuple() {
        Deque<Tuple> s = OUTER_TUPLES.get();
        return (s == null || s.isEmpty()) ? null : s.peekLast();
    }

    /** 挂入/清除线程变量回退元组：替换整个外层栈为单帧（null = 清除）。 */
    public static void setVariableTuple(Tuple t) {
        if (t == null) {
            OUTER_TUPLES.remove();
            return;
        }
        Deque<Tuple> s = OUTER_TUPLES.get();
        if (s == null) {
            s = new ArrayDeque<>();
            OUTER_TUPLES.set(s);
        }
        s.clear();
        s.addLast(t); // 栈底 = 变量帧
    }

    /** #47 子查询求值：压入当前外层行（栈顶 = 最近一层外层）。 */
    private static void pushOuter(Tuple t) {
        Deque<Tuple> s = OUTER_TUPLES.get();
        if (s == null) {
            s = new ArrayDeque<>();
            OUTER_TUPLES.set(s);
        }
        s.addLast(t);
    }

    /** #47 子查询求值结束：弹出当前外层行（栈空则清除线程状态，防泄漏）。 */
    private static void popOuter() {
        Deque<Tuple> s = OUTER_TUPLES.get();
        if (s != null) {
            s.pollLast();
            if (s.isEmpty()) {
                OUTER_TUPLES.remove();
            }
        }
    }

    /** F2 当前线程执行器引用（子查询求值经此回调执行内层 SELECT）；无则 null。 */
    private static final ThreadLocal<Executor> CURRENT_EXECUTOR = new ThreadLocal<>();

    /** 当前线程绑定执行器（无则 null，此时子查询求值会报错）。 */
    public static Executor currentExecutor() {
        return CURRENT_EXECUTOR.get();
    }

    /**
     * B1-3 语句级子查询缓存：非相关 IN/EXISTS 子查询首次求值物化一次，本语句内复用。
     * <p>
     * 键 = 子查询 AST 节点实例（InExpr / SelectStmt，每次 parse 唯一），值 = 物化结果
     * （IN = {@code List<Object[]>} 行、EXISTS = {@code Boolean}）。每顶层语句开始清空
     * （{@link #beginStatement()}）。子查询经 {@code executeSelectWithCtes} 直连执行、
     * 不经 {@code Executor.executeInner}（不触发 RC beginStatement），故语句内结果稳定，
     * 缓存正确。仅缓存「非相关」且「无易变函数」的子查询。
     */
    /** B1-3 测试钩子：子查询实际执行次数（缓存命中不计）。 */
    public static final java.util.concurrent.atomic.AtomicLong subqueryExecutions =
            new java.util.concurrent.atomic.AtomicLong();

    private static final ThreadLocal<Map<Object, Object>> SUBQUERY_CACHE = new ThreadLocal<>();

    /** B1-3 顶层语句开始：清空语句级子查询缓存（Executor.executeInner 调用）。 */
    public static void beginStatement() {
        SUBQUERY_CACHE.remove();
    }

    private static Map<Object, Object> subqueryCache() {
        Map<Object, Object> m = SUBQUERY_CACHE.get();
        if (m == null) {
            m = new HashMap<>();
            SUBQUERY_CACHE.set(m);
        }
        return m;
    }

    /**
     * B1-3 相关性子查询检测标记：{@link #USED_OUTER} = 求值期间是否有列引用回退到任意外层元组
     * （{@link #OUTER_TUPLES} 栈，含 SQL 外层行与过程/触发器变量帧）。嵌套子查询各自保存/还原，
     * 且内层相关向栈上层传播（OR 合并）——S2 引用 S0 时 S1 同样不缓存。
     */
    private static final ThreadLocal<Boolean> USED_OUTER = new ThreadLocal<>();

    /** 绑定当前线程执行器，返回先前值（供 finally 还原）。 */
    public static Executor setCurrentExecutor(Executor e) {
        Executor prev = CURRENT_EXECUTOR.get();
        CURRENT_EXECUTOR.set(e);
        return prev;
    }

    public static Object eval(Expression expr, Tuple tuple) {
        return eval(expr, tuple, Collections.<String, Expression>emptyMap());
    }

    public static Object eval(Expression expr, Tuple tuple, Map<String, Expression> aliases) {
        if (expr instanceof LiteralExpr) {
            LiteralExpr lit = (LiteralExpr) expr;
            switch (lit.kind()) {
                case INT:
                    return lit.longValue();
                case DOUBLE:
                    return lit.doubleValue();
                case STRING:
                    return lit.stringValue();
                case BOOL:
                    return lit.boolValue();
                default:
                    return null; // NULL
            }
        }
        if (expr instanceof ColumnRefExpr) {
            ColumnRefExpr ref = (ColumnRefExpr) expr;
            int idx = resolveColumn(tuple, ref);
            if (idx >= 0) {
                return tuple.get(idx);
            }
            // 别名回退：ORDER BY 引用 SELECT 别名（如 SELECT a+1 AS x ... ORDER BY x）
            if (ref.table() == null && aliases.containsKey(ref.column().toLowerCase(Locale.ROOT))) {
                return eval(aliases.get(ref.column().toLowerCase(Locale.ROOT)), tuple, aliases);
            }
            // #47 外层元组栈回退（栈底 = 过程/触发器「变量即列」帧，其上 = 逐层子查询外层行）：
            // 从栈顶（最近外层）向下逐层解析，支持多层相关与过程变量在子查询内引用。
            Deque<Tuple> stack = OUTER_TUPLES.get();
            if (stack != null) {
                for (Iterator<Tuple> it = stack.descendingIterator(); it.hasNext(); ) {
                    Tuple vt = it.next();
                    int vi = ref.table() == null
                            ? vt.schema().indexOfColumn(ref.column())
                            : vt.schema().indexOf(ref.table(), ref.column());
                    if (vi == TupleSchema.AMBIGUOUS) {
                        throw new SqlExecException("ambiguous variable: " + ref.column());
                    }
                    if (vi >= 0) {
                        // B1-3 #47：回退到任意外层元组（SQL 外层行或过程变量帧）→ 相关，不缓存
                        USED_OUTER.set(Boolean.TRUE);
                        return vt.get(vi);
                    }
                }
            }
            throw new SqlExecException(com.github.obhen233.type.errorcode.ErrorCode.COLUMN_NOT_FOUND,
                    "unknown column: " + ref);
        }
        if (expr instanceof UnaryExpr) {
            UnaryExpr u = (UnaryExpr) expr;
            Object v = eval(u.operand(), tuple, aliases);
            switch (u.op()) {
                case NOT:
                    return Values.not3(v);
                case MINUS:
                    return Values.negate(v);
                case PLUS:
                    return v;
                default:
                    throw new SqlExecException("unsupported unary operator: " + u.op());
            }
        }
        if (expr instanceof BinaryExpr) {
            BinaryExpr b = (BinaryExpr) expr;
            TokenType op = b.op();
            switch (op) {
                case AND: {
                    // B1-2 短路：左为 FALSE ⇒ 结果必 FALSE，不求值右（避免浪费/右表达式错误）
                    Object lv = eval(b.left(), tuple, aliases);
                    if (Values.isFalse(lv)) {
                        return Boolean.FALSE;
                    }
                    return Values.and3(lv, eval(b.right(), tuple, aliases));
                }
                case OR: {
                    // B1-2 短路：左为 TRUE ⇒ 结果必 TRUE，不求值右
                    Object lv = eval(b.left(), tuple, aliases);
                    if (Values.isTrue(lv)) {
                        return Boolean.TRUE;
                    }
                    return Values.or3(lv, eval(b.right(), tuple, aliases));
                }
                case EQ:
                case NEQ:
                case LT:
                case GT:
                case LE:
                case GE: {
                    Object lv = eval(b.left(), tuple, aliases);
                    Object rv = eval(b.right(), tuple, aliases);
                    return Values.compare3(op, lv, rv, resolveComparisonCollation(b.left(), b.right(), tuple));
                }
                case PLUS:
                    return Values.add(eval(b.left(), tuple, aliases), eval(b.right(), tuple, aliases));
                case MINUS:
                    return Values.sub(eval(b.left(), tuple, aliases), eval(b.right(), tuple, aliases));
                case STAR:
                    return Values.mul(eval(b.left(), tuple, aliases), eval(b.right(), tuple, aliases));
                case SLASH:
                    return Values.div(eval(b.left(), tuple, aliases), eval(b.right(), tuple, aliases));
                case CONCAT: { // P21 postgres ||：任一为空 → null
                    Object lv = eval(b.left(), tuple, aliases);
                    Object rv = eval(b.right(), tuple, aliases);
                    if (lv == null || rv == null) {
                        return null;
                    }
                    return String.valueOf(lv) + String.valueOf(rv);
                }
                default:
                    throw new SqlExecException("unsupported binary operator: " + op);
            }
        }
        if (expr instanceof FuncCallExpr) {
            return Functions.eval((FuncCallExpr) expr, tuple, aliases);
        }
        if (expr instanceof NextValueForExpr) {
            ExecContext ctx = ExecContext.current();
            if (ctx == null) {
                throw new SqlExecException("sequence context not bound");
            }
            return ctx.nextValue(((NextValueForExpr) expr).sequenceName());
        }
        if (expr instanceof LikeExpr) {
            LikeExpr like = (LikeExpr) expr;
            Object lv = eval(like.left(), tuple, aliases);
            Object rv = eval(like.right(), tuple, aliases);
            if (lv == null || rv == null) {
                return null;
            }
            // P21 postgres ILIKE：折叠大小写后按二进制 collation 匹配
            boolean m;
            if (like.caseInsensitive()) {
                m = likeMatch(String.valueOf(lv).toLowerCase(Locale.ROOT),
                        String.valueOf(rv).toLowerCase(Locale.ROOT),
                        Collations.binary(CharsetCodec.DEFAULT_CHARSET));
            } else {
                m = likeMatch(String.valueOf(lv), String.valueOf(rv),
                        resolveComparisonCollation(like.left(), like.right(), tuple));
            }
            return like.negated() ? !m : m;
        }
        if (expr instanceof ConvertExpr) {
            ConvertExpr c = (ConvertExpr) expr;
            Object v = eval(c.source(), tuple, aliases);
            if (v == null) {
                return null;
            }
            Charset cs = CharsetCodec.resolve(c.charset());
            // STRICT 编码 → 解码校验：不可表示字符抛 SqlExecException
            byte[] encoded;
            try {
                encoded = CharsetCodec.encode(String.valueOf(v), cs, CharsetCodec.Mode.STRICT);
            } catch (IllegalArgumentException e) {
                throw new SqlExecException("character '" + String.valueOf(v)
                        + "' cannot be represented in charset " + cs.name());
            }
            return CharsetCodec.decode(encoded, cs);
        }
        if (expr instanceof CastExpr) {
            CastExpr c = (CastExpr) expr;
            Object v = eval(c.source(), tuple, aliases);
            if (v == null) {
                return null;
            }
            switch (c.type()) {
                case INT:
                case BIGINT:
                    return Values.asLong(v);
                case FLOAT:
                case DOUBLE:
                    return Values.asDouble(v);
                case VARCHAR:
                    if (v instanceof byte[]) {
                        // B16：VARBINARY → VARCHAR 按目标字符集解码（避免 String.valueOf(byte[]) 输出 "[B@..." 垃圾）
                        Charset cs = c.charset() != null ? CharsetCodec.resolve(c.charset())
                                : CharsetCodec.DEFAULT_CHARSET;
                        try {
                            return CharsetCodec.decode((byte[]) v, cs);
                        } catch (IllegalArgumentException e) {
                            throw new SqlExecException("cannot decode VARBINARY value as charset " + cs.name());
                        }
                    }
                    if (c.charset() != null) {
                        Charset cs = CharsetCodec.resolve(c.charset());
                        try {
                            return CharsetCodec.decode(CharsetCodec.encode(String.valueOf(v), cs,
                                    CharsetCodec.Mode.STRICT), cs);
                        } catch (IllegalArgumentException e) {
                            throw new SqlExecException("character '" + String.valueOf(v)
                                    + "' cannot be represented in charset " + cs.name());
                        }
                    }
                    return String.valueOf(v);
                case VARBINARY: {
                    Charset cs = c.charset() != null ? CharsetCodec.resolve(c.charset())
                            : CharsetCodec.DEFAULT_CHARSET;
                    try {
                        return CharsetCodec.encode(String.valueOf(v), cs, CharsetCodec.Mode.STRICT);
                    } catch (IllegalArgumentException e) {
                        throw new SqlExecException("character '" + String.valueOf(v)
                                + "' cannot be represented in charset " + cs.name());
                    }
                }
                default:
                    throw new SqlExecException("unsupported CAST target type: " + c.type());
            }
        }
        if (expr instanceof BetweenExpr) {
            BetweenExpr b = (BetweenExpr) expr;
            Object v = eval(b.value(), tuple, aliases);
            if (v == null) {
                return null;
            }
            Object lo = eval(b.low(), tuple, aliases);
            Object hi = eval(b.high(), tuple, aliases);
            if (lo == null || hi == null) {
                return null;
            }
            Collation col = resolveComparisonCollation(b.value(), b.low(), tuple);
            boolean r = Values.compare(v, lo, col) >= 0 && Values.compare(v, hi, col) <= 0;
            return b.negated() ? !r : r;
        }
        if (expr instanceof IsExpr) {
            IsExpr is = (IsExpr) expr;
            Object v = eval(is.operand(), tuple, aliases);
            boolean r;
            switch (is.kind()) {
                case NULL:
                    r = v == null;
                    break;
                case TRUE:
                    r = v instanceof Boolean && (Boolean) v;
                    break;
                default: // FALSE：仅 Boolean.FALSE 为真（NULL IS FALSE 为假）
                    r = Boolean.FALSE.equals(v);
                    break;
            }
            return is.negated() ? !r : r;
        }
        if (expr instanceof InExpr) {
            InExpr in = (InExpr) expr;
            Object v = eval(in.value(), tuple, aliases);
            Boolean r;
            if (in.isSubquery()) {
                r = inSubquery3(in, v, tuple, aliases);
            } else {
                r = inList3(in, v, tuple, aliases);
            }
            return in.negated() ? Values.not3(r) : r;
        }
        if (expr instanceof ExistsExpr) {
            return exists3(((ExistsExpr) expr).subquery(), tuple);
        }
        if (expr instanceof CaseExpr) {
            CaseExpr c = (CaseExpr) expr;
            if (c.base() != null) {
                Object base = eval(c.base(), tuple, aliases);
                for (CaseExpr.When w : c.whens()) {
                    Object wv = eval(w.when(), tuple, aliases);
                    // 简单 CASE：base 与 WHEN 值相等（NULL 与任何值都不等 → 落入 ELSE/NULL）
                    if (base != null && wv != null
                            && Values.equals(base, wv,
                            resolveComparisonCollation(c.base(), w.when(), tuple))) {
                        return eval(w.then(), tuple, aliases);
                    }
                }
            } else {
                for (CaseExpr.When w : c.whens()) {
                    if (Values.truthy(eval(w.when(), tuple, aliases))) {
                        return eval(w.then(), tuple, aliases);
                    }
                }
            }
            return c.elseExpr() != null ? eval(c.elseExpr(), tuple, aliases) : null;
        }
        if (expr instanceof StarExpr) {
            throw new SqlExecException("'*' is not allowed in this expression context");
        }
        throw new SqlExecException("unsupported expression: " + expr);
    }

    // ==================== F2 子查询求值 ====================

    /** {@code value IN (SELECT ...)}：值表在列 collation 下等值匹配；子查询行含 NULL → 三值 NULL。 */
    private static Boolean inSubquery3(InExpr in, Object v, Tuple tuple, Map<String, Expression> aliases) {
        if (v == null) {
            return null; // NULL IN (subquery) → NULL
        }
        Executor ex = currentExecutor();
        if (ex == null) {
            throw new SqlExecException("subquery requires an active executor context");
        }
        Collation col = resolveComparisonCollation(in.value(), null, tuple);
        Boolean prevUsed = USED_OUTER.get();
        pushOuter(tuple); // #47 相关子查询：内层列引用回退到外层元组栈（可多层）
        USED_OUTER.set(Boolean.FALSE);
        try {
            // B1-3 缓存：非相关且无易变函数的子查询，本语句内只执行一次
            List<Object[]> rows;
            Object cached = subqueryCache().get(in);
            if (cached != null) {
                rows = cachedRows(cached);
            } else {
                subqueryExecutions.incrementAndGet();
                QueryResult r = ex.executeSelectWithCtes(in.subquery(), null);
                rows = r.rows();
                if (USED_OUTER.get() != Boolean.TRUE && !subqueryVolatile(in.subquery())) {
                    subqueryCache().put(in, rows);
                }
            }
            boolean sawNull = false;
            for (Object[] row : rows) {
                Object item = row[0];
                if (item == null) {
                    sawNull = true;
                    continue;
                }
                if (Values.equals(v, item, col)) {
                    return Boolean.TRUE;
                }
            }
            return sawNull ? null : Boolean.FALSE;
        } finally {
            popOuter();
            // #47：内层相关向栈上层传播（本层相关 → 外层也不缓存）
            USED_OUTER.set(Boolean.TRUE.equals(USED_OUTER.get()) ? Boolean.TRUE : prevUsed);
        }
    }

    /** {@code value IN (v1, v2, ...)}：值表求值后逐项等值匹配；列表含 NULL → 三值 NULL。 */
    private static Boolean inList3(InExpr in, Object v, Tuple tuple, Map<String, Expression> aliases) {
        if (v == null) {
            return null; // NULL IN (list) → NULL
        }
        Collation col = resolveComparisonCollation(in.value(),
                in.list().isEmpty() ? null : in.list().get(0), tuple);
        boolean sawNull = false;
        for (Expression e : in.list()) {
            Object item = eval(e, tuple, aliases);
            if (item == null) {
                sawNull = true;
                continue;
            }
            if (Values.equals(v, item, col)) {
                return Boolean.TRUE;
            }
        }
        return sawNull ? null : Boolean.FALSE;
    }

    /** {@code EXISTS (SELECT ...)}：子查询返回 ≥1 行 → TRUE；相关子查询经外层元组回退。 */
    private static Boolean exists3(SelectStmt sub, Tuple tuple) {
        Executor ex = currentExecutor();
        if (ex == null) {
            throw new SqlExecException("subquery requires an active executor context");
        }
        Boolean prevUsed = USED_OUTER.get();
        pushOuter(tuple); // #47 相关子查询：内层列引用回退到外层元组栈（可多层）
        USED_OUTER.set(Boolean.FALSE);
        try {
            // B1-3 缓存：非相关且无易变函数的子查询，本语句内只执行一次
            Object cached = subqueryCache().get(sub);
            if (cached != null) {
                return (Boolean) cached;
            }
            subqueryExecutions.incrementAndGet();
            QueryResult r = ex.executeSelectWithCtes(sub, null);
            Boolean result = !r.rows().isEmpty();
            if (USED_OUTER.get() != Boolean.TRUE && !subqueryVolatile(sub)) {
                subqueryCache().put(sub, result);
            }
            return result;
        } finally {
            popOuter();
            // #47：内层相关向栈上层传播（本层相关 → 外层也不缓存）
            USED_OUTER.set(Boolean.TRUE.equals(USED_OUTER.get()) ? Boolean.TRUE : prevUsed);
        }
    }

    // ==================== B1-3 缓存辅助 ====================

    @SuppressWarnings("unchecked")
    private static List<Object[]> cachedRows(Object cached) {
        return (List<Object[]>) cached;
    }

    /** 易变函数白名单：含这些调用的子查询不缓存（逐次求值可能不同 / 有副作用）。 */
    private static final Set<String> VOLATILE_FUNCTIONS;

    static {
        Set<String> s = new HashSet<>();
        s.add("RAND");
        s.add("NOW");
        s.add("CURDATE");
        s.add("CURTIME");
        s.add("NEXTVAL");
        s.add("CURRVAL");
        s.add("LAST_INSERT_ID");
        VOLATILE_FUNCTIONS = Collections.unmodifiableSet(s);
    }

    /** 子查询（SELECT 列表/WHERE/HAVING/ORDER BY/JOIN ON）是否含易变函数或 NEXT VALUE FOR。 */
    private static boolean subqueryVolatile(SelectStmt sub) {
        for (SelectStmt.SelectItem it : sub.items()) {
            if (exprVolatile(it.expr())) {
                return true;
            }
        }
        if (sub.where() != null && exprVolatile(sub.where())) {
            return true;
        }
        if (sub.having() != null && exprVolatile(sub.having())) {
            return true;
        }
        for (SelectStmt.OrderItem o : sub.orderBy()) {
            if (exprVolatile(o.expr())) {
                return true;
            }
        }
        for (SelectStmt.Join j : sub.joins()) {
            if (j.on() != null && exprVolatile(j.on())) {
                return true;
            }
            if (j.isSubquery() && subqueryVolatile(j.subquery())) {
                return true;
            }
        }
        for (SelectStmt.TableSource src : sub.tables()) {
            if (src.isSubquery() && subqueryVolatile(src.subquery())) {
                return true;
            }
        }
        return false;
    }

    /** 表达式树是否含易变函数调用 / NEXT VALUE FOR（递归）。 */
    private static boolean exprVolatile(Expression e) {
        if (e instanceof FuncCallExpr) {
            FuncCallExpr f = (FuncCallExpr) e;
            if (VOLATILE_FUNCTIONS.contains(f.name().toUpperCase(Locale.ROOT))) {
                return true;
            }
            for (Expression a : f.args()) {
                if (exprVolatile(a)) {
                    return true;
                }
            }
            return false;
        }
        if (e instanceof NextValueForExpr) {
            return true; // NEXT VALUE FOR：推进序列副作用
        }
        if (e instanceof BinaryExpr) {
            BinaryExpr b = (BinaryExpr) e;
            return exprVolatile(b.left()) || exprVolatile(b.right());
        }
        if (e instanceof UnaryExpr) {
            return exprVolatile(((UnaryExpr) e).operand());
        }
        if (e instanceof BetweenExpr) {
            BetweenExpr b = (BetweenExpr) e;
            return exprVolatile(b.value()) || exprVolatile(b.low()) || exprVolatile(b.high());
        }
        if (e instanceof IsExpr) {
            return exprVolatile(((IsExpr) e).operand());
        }
        if (e instanceof LikeExpr) {
            LikeExpr l = (LikeExpr) e;
            return exprVolatile(l.left()) || exprVolatile(l.right());
        }
        if (e instanceof CastExpr) {
            return exprVolatile(((CastExpr) e).source());
        }
        if (e instanceof ConvertExpr) {
            return exprVolatile(((ConvertExpr) e).source());
        }
        if (e instanceof CaseExpr) {
            CaseExpr c = (CaseExpr) e;
            if (c.base() != null && exprVolatile(c.base())) {
                return true;
            }
            for (CaseExpr.When w : c.whens()) {
                if (exprVolatile(w.when()) || exprVolatile(w.then())) {
                    return true;
                }
            }
            return c.elseExpr() != null && exprVolatile(c.elseExpr());
        }
        if (e instanceof InExpr) {
            InExpr in = (InExpr) e;
            if (exprVolatile(in.value())) {
                return true;
            }
            for (Expression item : in.list()) {
                if (exprVolatile(item)) {
                    return true;
                }
            }
            return in.isSubquery() && subqueryVolatile(in.subquery());
        }
        if (e instanceof ExistsExpr) {
            return subqueryVolatile(((ExistsExpr) e).subquery());
        }
        if (e instanceof WindowCallExpr) {
            WindowCallExpr w = (WindowCallExpr) e;
            for (Expression a : w.args()) {
                if (exprVolatile(a)) {
                    return true;
                }
            }
        }
        return false; // ColumnRef/Literal/Star：无易变函数
    }

    // ==================== 排序规则 / LIKE（P14） ====================

    /** 比较两侧表达式可解析的列排序规则；无法解析时用默认二进制（UTF-8）。 */
    private static Collation resolveComparisonCollation(Expression left, Expression right, Tuple tuple) {
        Collation col = collationOf(left, tuple);
        if (col == null) {
            col = collationOf(right, tuple);
        }
        return col == null ? Collations.binary(CharsetCodec.DEFAULT_CHARSET) : col;
    }

    /** 列引用能解析出非二进制 collation 时返回之；否则 null（走既有比较路径）。 */
    private static Collation collationOf(Expression e, Tuple tuple) {
        if (e instanceof ColumnRefExpr) {
            ColumnRefExpr ref = (ColumnRefExpr) e;
            int idx = resolveColumn(tuple, ref);
            if (idx >= 0) {
                Collation c = tuple.schema().col(idx).collation;
                if (c != null && !c.isBinary()) {
                    return c;
                }
            }
        }
        return null;
    }

    /** LIKE 通配匹配：'%' 任意序列（含空）、'_' 单字符、字面字符按 collation.charEquals。 */
    static boolean likeMatch(String s, String pattern, Collation col) {
        // P2：简单常量 pattern 快速路径（无通配 → equals；%a/a%/a%b → ends/starts/contains），
        // 避免为每行分配 O(n*m) memo；含 _ 或内部多个 % 的复杂 pattern 才走 DP。
        Boolean fast = simpleLike(s, pattern, col);
        if (fast != null) {
            return fast;
        }
        Boolean[][] memo = new Boolean[s.length() + 1][pattern.length() + 1];
        return like(s, 0, pattern, 0, col, memo);
    }

    /**
     * 简单 LIKE pattern 快速匹配：仅由可选前导 {@code %}、一段无通配字面、可选尾随 {@code %}
     * 组成时映射到 equals/endsWith/startsWith/contains（字面字符按 collation.charEquals 逐字符）；
     * pattern 含 {@code _} 或内部 {@code %}（如 {@code a%b}、{@code a_b}）返回 null 走 DP。
     */
    private static Boolean simpleLike(String s, String pattern, Collation col) {
        int n = pattern.length();
        if (n == 0) {
            return s.isEmpty();
        }
        int start = 0;
        while (start < n && pattern.charAt(start) == '%') {
            start++;
        }
        int end = n;
        while (end > start && pattern.charAt(end - 1) == '%') {
            end--;
        }
        if (start == n) {
            return true; // 全 %：匹配任意串（含空串）
        }
        for (int i = start; i < end; i++) {
            char c = pattern.charAt(i);
            if (c == '%' || c == '_') {
                return null; // 内部通配 → DP
            }
        }
        String lit = pattern.substring(start, end);
        boolean leading = start > 0;
        boolean trailing = end < n;
        if (col.isBinary()) {
            if (leading && trailing) {
                return s.contains(lit);
            }
            if (leading) {
                return s.endsWith(lit);
            }
            if (trailing) {
                return s.startsWith(lit);
            }
            return s.equals(lit);
        }
        if (leading && trailing) {
            return containsCi(s, lit, col);
        }
        if (leading) {
            return endsWithCi(s, lit, col);
        }
        if (trailing) {
            return startsWithCi(s, lit, col);
        }
        return equalsCi(s, lit, col);
    }

    /** 无通配 pattern：长度相同且逐字符 collation 相等。 */
    private static boolean equalsCi(String s, String lit, Collation col) {
        if (s.length() != lit.length()) {
            return false;
        }
        for (int i = 0; i < lit.length(); i++) {
            if (!col.charEquals(lit.charAt(i), s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** pattern 尾随 %：s 以字面段开头（collation 逐字符）。 */
    private static boolean startsWithCi(String s, String lit, Collation col) {
        if (s.length() < lit.length()) {
            return false;
        }
        for (int i = 0; i < lit.length(); i++) {
            if (!col.charEquals(lit.charAt(i), s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** pattern 前导 %：s 以字面段结尾（collation 逐字符）。 */
    private static boolean endsWithCi(String s, String lit, Collation col) {
        if (s.length() < lit.length()) {
            return false;
        }
        int off = s.length() - lit.length();
        for (int i = 0; i < lit.length(); i++) {
            if (!col.charEquals(lit.charAt(i), s.charAt(off + i))) {
                return false;
            }
        }
        return true;
    }

    /** pattern 双侧 %：字面段作为 s 的子串出现（collation 逐字符）。 */
    private static boolean containsCi(String s, String lit, Collation col) {
        if (lit.isEmpty()) {
            return true;
        }
        int max = s.length() - lit.length();
        for (int i = 0; i <= max; i++) {
            boolean ok = true;
            for (int j = 0; j < lit.length(); j++) {
                if (!col.charEquals(lit.charAt(j), s.charAt(i + j))) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                return true;
            }
        }
        return false;
    }

    private static boolean like(String s, int si, String p, int pi, Collation col, Boolean[][] memo) {
        if (memo[si][pi] != null) {
            return memo[si][pi];
        }
        boolean res;
        if (pi == p.length()) {
            res = si == s.length();
        } else {
            char pc = p.charAt(pi);
            if (pc == '%') {
                res = like(s, si, p, pi + 1, col, memo)
                        || (si < s.length() && like(s, si + 1, p, pi, col, memo));
            } else if (pc == '_') {
                res = si < s.length() && like(s, si + 1, p, pi + 1, col, memo);
            } else {
                res = si < s.length() && col.charEquals(pc, s.charAt(si))
                        && like(s, si + 1, p, pi + 1, col, memo);
            }
        }
        memo[si][pi] = res;
        return res;
    }

    /** 列引用 → 元组索引；未限定列歧义抛错，未找到返回 -1。 */
    private static int resolveColumn(Tuple tuple, ColumnRefExpr ref) {
        TupleSchema schema = tuple.schema();
        if (ref.table() != null) {
            return schema.indexOf(ref.table(), ref.column());
        }
        int idx = schema.indexOfColumn(ref.column());
        if (idx == TupleSchema.AMBIGUOUS) {
            throw new SqlExecException("ambiguous column: " + ref.column());
        }
        return idx;
    }
}
