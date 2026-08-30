package com.github.obhen233.exec.operator;

import com.github.obhen233.exec.ExprEvaluator;
import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.TupleSchema;
import com.github.obhen233.exec.Values;
import com.github.obhen233.exec.window.WindowFrame;
import com.github.obhen233.exec.window.WindowFunctions;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.SelectStmt;
import com.github.obhen233.sql.ast.WindowCallExpr;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.collation.Collation;
import com.github.obhen233.type.collation.Collations;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 窗口算子（SQL99 P31）：物化子算子全部行 → 按 PARTITION BY 分组 → 区内按 ORDER BY 排序 →
 * 逐窗口调用在帧上求值 → 追加 {@code __winN} 列后按原序输出。
 * <p>
 * 分区键用 {@link Values#keyEquals(Object, Object, Collation)}/keyHash 归一化（1 与 1.0 同分区）；
 * 排序键与聚合/取值函数的列参数按来源列 collation（P14）。投影阶段经 {@code WindowPlan}
 * 把 {@code WindowCallExpr} 改写为 {@code __winN} 列引用。
 */
public final class WindowOp implements Operator {

    private final Operator child;
    private final List<WindowCallExpr> calls;
    private final TupleSchema outSchema;

    // 每调用预解析：分区/排序键 collation
    private final Collation[][] partCollations;
    private final Collation[][] orderCollations;

    private List<Tuple> output;
    private int pos;

    /** #36 B2：排序共享测试钩子——每 (partitionBy, orderBy) 签名每分区排序一次。 */
    public static final AtomicLong partitionSorts = new AtomicLong();

    public WindowOp(Operator child, List<WindowCallExpr> calls) {
        if (calls.isEmpty()) {
            throw new IllegalArgumentException("calls must be non-empty");
        }
        this.child = child;
        this.calls = calls;
        this.partCollations = new Collation[calls.size()][];
        this.orderCollations = new Collation[calls.size()][];
        for (int c = 0; c < calls.size(); c++) {
            WindowCallExpr call = calls.get(c);
            List<Expression> pb = call.spec().partitionBy();
            this.partCollations[c] = new Collation[pb.size()];
            for (int i = 0; i < pb.size(); i++) {
                this.partCollations[c][i] = collationOf(pb.get(i), child.schema());
            }
            List<SelectStmt.OrderItem> ob = call.spec().orderBy();
            this.orderCollations[c] = new Collation[ob.size()];
            for (int i = 0; i < ob.size(); i++) {
                this.orderCollations[c][i] = collationOf(ob.get(i).expr(), child.schema());
            }
        }
        List<TupleSchema.Col> cols = new ArrayList<>(child.schema().cols());
        for (int i = 0; i < calls.size(); i++) {
            cols.add(new TupleSchema.Col(null, "__win" + i, null));
        }
        this.outSchema = new TupleSchema(cols);
    }

    @Override
    public void open() {
        child.open();
        List<Tuple> rows = new ArrayList<>();
        Tuple t;
        while ((t = child.next()) != null) {
            rows.add(t);
        }
        child.close();

        // 每行 × 每调用的窗口值
        Object[][] win = new Object[rows.size()][calls.size()];
        Map<String, Expression> aliases = Collections.emptyMap();

        // #36 B2：按 (partitionBy, orderBy) 签名分组——同签名的调用共享一次分区分组与区内排序，
        // 仅窗口函数本身（帧/参数）按调用各自求值。多窗口函数并列时避免 K×P 次重复排序。
        Map<String, List<Integer>> shareGroups = new LinkedHashMap<>();
        for (int c = 0; c < calls.size(); c++) {
            String sig = specSignature(calls.get(c));
            List<Integer> g = shareGroups.get(sig);
            if (g == null) {
                g = new ArrayList<>();
                shareGroups.put(sig, g);
            }
            g.add(c);
        }

        for (List<Integer> callGroup : shareGroups.values()) {
            int rep = callGroup.get(0); // 代表调用：其分区/排序键结构决定分组与排序
            WindowCallExpr repCall = calls.get(rep);
            List<Expression> pb = repCall.spec().partitionBy();
            List<SelectStmt.OrderItem> ob = repCall.spec().orderBy();

            // 1) 分区键求值 → 分组（每行一次，供整个签名共享）
            Object[][] partKeys = new Object[rows.size()][pb.size()];
            for (int i = 0; i < rows.size(); i++) {
                for (int k = 0; k < pb.size(); k++) {
                    partKeys[i][k] = ExprEvaluator.eval(pb.get(k), rows.get(i), aliases);
                }
            }
            Map<PartKey, List<Integer>> groups = new HashMap<>();
            for (int i = 0; i < rows.size(); i++) {
                PartKey k = new PartKey(partKeys[i], partCollations[rep]);
                List<Integer> g = groups.get(k);
                if (g == null) {
                    g = new ArrayList<>();
                    groups.put(k, g);
                }
                g.add(i);
            }

            // 2) 每分区：区内排序一次 → 组内各调用在共享排序分区上求值
            for (List<Integer> group : groups.values()) {
                SharedPartition sp = buildShared(repCall, rep, rows, group, ob, aliases);
                if (sp == null) {
                    continue;
                }
                for (int c : callGroup) {
                    evaluateShared(sp, calls.get(c), c, aliases, win);
                }
            }
        }

        // 3) 按原序追加窗口列输出
        int base = child.schema().size();
        output = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            Object[] vals = new Object[base + calls.size()];
            Object[] src = rows.get(i).values();
            System.arraycopy(src, 0, vals, 0, base);
            for (int c = 0; c < calls.size(); c++) {
                vals[base + c] = win[i][c];
            }
            output.add(new Tuple(outSchema, vals, rows.get(i).row()));
        }
        pos = 0;
    }

    /** #36 B2：分区/排序规范的规范签名（结构相等 → 字符串相等，即可共享分区分组与排序）。 */
    private String specSignature(WindowCallExpr call) {
        StringBuilder sb = new StringBuilder();
        for (Expression e : call.spec().partitionBy()) {
            sb.append(e.toString()).append(';');
        }
        sb.append('|');
        for (SelectStmt.OrderItem it : call.spec().orderBy()) {
            sb.append(it.expr().toString()).append(it.desc() ? '-' : '+').append(';');
        }
        return sb.toString();
    }

    /** #36 B2：单分区共享排序结果（分区内排序一次，组内多个窗口调用复用）。 */
    private static final class SharedPartition {
        final List<Tuple> partition;   // 排序后的分区行
        final Object[][] sortedKeys;   // 各行排序键（WindowFrame 按排序位置索引）
        final int[] sortedLocal;       // 排序位置 → 分区内局部索引
        final int[] local;             // 分区内局部索引 → 全局行索引

        SharedPartition(List<Tuple> partition, Object[][] sortedKeys, int[] sortedLocal, int[] local) {
            this.partition = partition;
            this.sortedKeys = sortedKeys;
            this.sortedLocal = sortedLocal;
            this.local = local;
        }
    }

    /** #36 B2：构建共享排序分区（排序一次）；分区为空返回 null。 */
    private SharedPartition buildShared(WindowCallExpr rep, int repIdx, List<Tuple> rows,
                                        List<Integer> group, List<SelectStmt.OrderItem> ob,
                                        Map<String, Expression> aliases) {
        int n = group.size();
        if (n == 0) {
            return null;
        }
        partitionSorts.incrementAndGet();
        final int[] local = new int[n]; // 分区位置 → 全局行索引
        final Object[][] orderKeys = new Object[n][ob.size()];
        for (int i = 0; i < n; i++) {
            local[i] = group.get(i);
            Tuple row = rows.get(local[i]);
            for (int k = 0; k < ob.size(); k++) {
                orderKeys[i][k] = ExprEvaluator.eval(ob.get(k).expr(), row, aliases);
            }
        }
        final Collation[] ocols = orderCollations[repIdx];
        List<Integer> order = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            order.add(i);
        }
        Collections.sort(order, new Comparator<Integer>() {
            @Override
            public int compare(Integer i, Integer j) {
                Object[] ka = orderKeys[i];
                Object[] kb = orderKeys[j];
                for (int k = 0; k < ocols.length; k++) {
                    int cmp = Values.compare(ka[k], kb[k], ocols[k]);
                    if (cmp != 0) {
                        return ob.get(k).desc() ? -cmp : cmp;
                    }
                }
                return 0;
            }
        });

        // 排序后分区行与其排序键（WindowFrame 需按排序位置索引）
        List<Tuple> partition = new ArrayList<>(n);
        Object[][] sortedKeys = new Object[n][ob.size()];
        int[] sortedLocal = new int[n];
        for (int i = 0; i < n; i++) {
            int p = order.get(i);
            sortedLocal[i] = p;
            partition.add(rows.get(local[p]));
            sortedKeys[i] = orderKeys[p];
        }
        return new SharedPartition(partition, sortedKeys, sortedLocal, local);
    }

    /** #36 B2：在共享排序分区上求单个窗口函数值（帧按各调用自己的 frame 规范构建）。 */
    private void evaluateShared(SharedPartition sp, WindowCallExpr call, int callIdx,
                                Map<String, Expression> aliases, Object[][] win) {
        int n = sp.partition.size();
        List<SelectStmt.OrderItem> ob = call.spec().orderBy();
        WindowFrame wf = new WindowFrame(n, call.spec().frame(), !ob.isEmpty(),
                sp.sortedKeys, orderCollations[callIdx]);
        // #29 P1：聚合作窗口一次批量求值（前缀和/滑动窗口，增量 O(n)），
        // 替代逐行对帧 for 循环重算（默认累积帧下 O(n²)）
        if (WindowFunctions.isAggregateWindow(call.name())) {
            Object[] agg = WindowFunctions.evalAggregate(
                    call.name(), call.args(), sp.partition, wf, aliases);
            for (int i = 0; i < n; i++) {
                win[sp.local[sp.sortedLocal[i]]][callIdx] = agg[i];
            }
            return;
        }
        for (int i = 0; i < n; i++) {
            int[] frame = wf.bounds(i);
            win[sp.local[sp.sortedLocal[i]]][callIdx] = WindowFunctions.eval(
                    call.name(), call.args(), sp.partition, i, frame, wf, aliases);
        }
    }

    @Override
    public Tuple next() {
        return pos < output.size() ? output.get(pos++) : null;
    }

    @Override
    public void close() {
        output = null;
    }

    @Override
    public TupleSchema schema() {
        return outSchema;
    }

    /** 表达式排序规则（P14）：列引用 → 来源列 collation；否则默认二进制。 */
    private static Collation collationOf(Expression e, TupleSchema schema) {
        if (e instanceof ColumnRefExpr) {
            ColumnRefExpr ref = (ColumnRefExpr) e;
            int idx = ref.table() != null ? schema.indexOf(ref.table(), ref.column())
                    : schema.indexOfColumn(ref.column());
            if (idx >= 0 && schema.col(idx).collation != null) {
                return schema.col(idx).collation;
            }
        }
        return Collations.binary(CharsetCodec.DEFAULT_CHARSET);
    }

    /** 分区键：按各列 collation 的 keyEquals/keyHash 判等（数值跨类型归一化）。 */
    private static final class PartKey {
        private final Object[] values;
        private final Collation[] collations;

        PartKey(Object[] values, Collation[] collations) {
            this.values = values;
            this.collations = collations;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof PartKey)) {
                return false;
            }
            PartKey pk = (PartKey) o;
            for (int i = 0; i < values.length; i++) {
                if (!Values.keyEquals(values[i], pk.values[i], collations[i])) {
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
}
