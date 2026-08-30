package com.github.obhen233.exec.operator;

import com.github.obhen233.exec.ExprEvaluator;
import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.TupleSchema;
import com.github.obhen233.exec.Values;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.SelectStmt;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.collation.Collation;
import com.github.obhen233.type.collation.Collations;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * 排序算子：物化子算子全部行，按 ORDER BY 项（每项含升降序标志）排序后逐行输出。
 * <p>
 * 排序键在打开时一次性预计算（每行每个 ORDER 项求值一次），避免比较过程重复求值。
 * {@code aliases} 支持按 SELECT 别名排序（如 {@code ORDER BY x} 引用 {@code AS x}）。
 * 每项预解析排序规则（P14）：列引用 → 来源列 collation（经别名回退），否则默认二进制。
 * <p>
 * #32 P4 TOP-N：分页（PAGE 0 起前向页 / LIMIT/OFFSET）只需输出序前 {@code limit} 行时，
 * 走**有界堆**部分排序（O(n log limit) + 只保留 limit 行内存，替代全量 O(n log n)）；
 * 同键按输入序稳定（堆内 seq 决胜），与全量排序输出一致。
 */
public final class OrderByOp implements Operator {

    private final Operator child;
    private final List<SelectStmt.OrderItem> orderItems;
    private final Map<String, Expression> aliases;
    private final Collation[] itemCollations;
    /** #32 上限行数：>0 时只保留输出序前 limit 行（部分排序）；0 = 全量排序。 */
    private final int limit;
    private List<Tuple> materialized;
    private int pos;

    public OrderByOp(Operator child, List<SelectStmt.OrderItem> orderItems, Map<String, Expression> aliases) {
        this(child, orderItems, aliases, 0);
    }

    /** #32 P4：limit > 0 时只排序输出序前 limit 行（PAGE/SIZE、LIMIT/OFFSET 前向分页可用）。 */
    public OrderByOp(Operator child, List<SelectStmt.OrderItem> orderItems, Map<String, Expression> aliases,
                     int limit) {
        this.child = child;
        this.orderItems = orderItems;
        this.aliases = aliases;
        this.limit = limit;
        this.itemCollations = new Collation[orderItems.size()];
        for (int i = 0; i < orderItems.size(); i++) {
            this.itemCollations[i] = collationOf(orderItems.get(i).expr(), child.schema(), aliases);
        }
    }

    @Override
    public void open() {
        child.open();
        if (limit > 0) {
            openTopN();
        } else {
            openFullSort();
        }
    }

    /** 全量排序：预计算全部键 → 索引稳定重排。 */
    private void openFullSort() {
        List<Object[]> keys = new ArrayList<>();
        List<Tuple> rows = new ArrayList<>();
        Tuple t;
        while ((t = child.next()) != null) {
            Object[] k = new Object[orderItems.size()];
            for (int i = 0; i < orderItems.size(); i++) {
                k[i] = ExprEvaluator.eval(orderItems.get(i).expr(), t, aliases);
            }
            keys.add(k);
            rows.add(t);
        }
        child.close();
        // 按排序键稳定重排（索引序比较，避免重复求值）
        List<Integer> order = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            order.add(i);
        }
        Collections.sort(order, new Comparator<Integer>() {
            @Override
            public int compare(Integer i, Integer j) {
                return compareKeys(keys.get(i), keys.get(j), Integer.compare(i, j));
            }
        });
        materialized = new ArrayList<>(rows.size());
        for (int i : order) {
            materialized.add(rows.get(i));
        }
        pos = 0;
    }

    /**
     * #32 P4 部分排序：有界堆只保留输出序前 {@code limit} 行。
     * 堆按「输出序反序」组织（根 = 当前最坏行），超限即弹根；同键按输入序稳定（seq 决胜）。
     * 收尾反向弹堆（最坏→最好）再整体反转即得输出序。
     */
    private void openTopN() {
        PriorityQueue<KeyedRow> heap = new PriorityQueue<>(Math.max(1, Math.min(limit, 1024)) + 1,
                new Comparator<KeyedRow>() {
                    @Override
                    public int compare(KeyedRow a, KeyedRow b) {
                        int c = compareKeys(a.key, b.key, Integer.compare(a.seq, b.seq));
                        return c == 0 ? 0 : -c; // 反序：根 = 输出序最后
                    }
                });
        int seq = 0;
        Tuple t;
        while ((t = child.next()) != null) {
            Object[] k = new Object[orderItems.size()];
            for (int i = 0; i < orderItems.size(); i++) {
                k[i] = ExprEvaluator.eval(orderItems.get(i).expr(), t, aliases);
            }
            heap.add(new KeyedRow(k, t, seq++));
            if (heap.size() > limit) {
                heap.poll(); // 弹出最坏行（堆根）
            }
        }
        child.close();
        materialized = new ArrayList<>(heap.size());
        KeyedRow kr;
        while ((kr = heap.poll()) != null) {
            materialized.add(kr.row);
        }
        Collections.reverse(materialized); // 弹出为最坏→最好，反转得输出序
        pos = 0;
    }

    /** 按键比较器（升/降序），同键按输入序决胜（保证与全量排序一致且稳定）。 */
    private int compareKeys(Object[] ka, Object[] kb, int tiebreak) {
        for (int k = 0; k < orderItems.size(); k++) {
            int c = Values.compare(ka[k], kb[k], itemCollations[k]);
            if (c != 0) {
                return orderItems.get(k).desc() ? -c : c;
            }
        }
        return tiebreak;
    }

    @Override
    public Tuple next() {
        return pos < materialized.size() ? materialized.get(pos++) : null;
    }

    @Override
    public void close() {
        materialized = null;
    }

    @Override
    public TupleSchema schema() {
        return child.schema();
    }

    /** ORDER BY 项排序规则（P14）：列引用 → 来源列 collation（未限定列经别名回退）；否则默认二进制。 */
    private static Collation collationOf(Expression e, TupleSchema schema, Map<String, Expression> aliases) {
        if (e instanceof ColumnRefExpr) {
            ColumnRefExpr ref = (ColumnRefExpr) e;
            int idx = ref.table() != null ? schema.indexOf(ref.table(), ref.column())
                    : schema.indexOfColumn(ref.column());
            if (idx < 0 && ref.table() == null) {
                // 别名回退：ORDER BY 引用 SELECT 别名 → 解析别名表达式的来源列
                Expression aliasExpr = aliases.get(ref.column().toLowerCase(Locale.ROOT));
                if (aliasExpr instanceof ColumnRefExpr) {
                    idx = ((ColumnRefExpr) aliasExpr).table() != null
                            ? schema.indexOf(((ColumnRefExpr) aliasExpr).table(),
                                    ((ColumnRefExpr) aliasExpr).column())
                            : schema.indexOfColumn(((ColumnRefExpr) aliasExpr).column());
                }
            }
            if (idx >= 0) {
                return schema.col(idx).collation;
            }
        }
        return Collations.binary(CharsetCodec.DEFAULT_CHARSET);
    }

    /** #32 堆内条目：排序键 + 行 + 输入序号（稳定决胜）。 */
    private static final class KeyedRow {
        final Object[] key;
        final Tuple row;
        final int seq;

        KeyedRow(Object[] key, Tuple row, int seq) {
            this.key = key;
            this.row = row;
            this.seq = seq;
        }
    }
}
