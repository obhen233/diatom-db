package com.github.obhen233.exec.operator;

import com.github.obhen233.exec.ExprEvaluator;
import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.TupleSchema;
import com.github.obhen233.exec.Values;
import com.github.obhen233.sql.TokenType;
import com.github.obhen233.sql.ast.BinaryExpr;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.collation.Collation;
import com.github.obhen233.type.collation.Collations;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 哈希连接算子：对右表按连接键构建哈希表（build 阶段），再逐左行探测（probe 阶段）。
 * <p>
 * 仅支持 ON 为简单等值 {@code leftCol = rightCol}（左右各一列，可限定/未限定，列名不歧义）。
 * 构建键用 {@link Values#keyEquals}/{@link Values#keyHash}（数值跨类型等价、字节按内容）。
 * 两侧连接列 collation 一致（同为二进制或同为同一非二进制）时按 collation 判等（P14）；
 * 一侧二进制一侧 _ci，或两侧非二进制但不同 → 回落嵌套循环。
 * ON 的完整表达式仍作为后置过滤（防御等值两侧类型/编码之外的偏差）。
 */
public final class HashJoinOp implements Operator {

    private final Operator left;
    private final Operator right;
    private final Expression on;       // 完整 ON（简单等值）
    private final int leftKeyIndex;
    private final int rightKeyIndex;
    private final int buildKeyIndex;   // build 侧连接列
    private final int probeKeyIndex;   // probe 侧连接列
    private final Collation keyColl;   // 连接键排序规则（P14；二进制 → 旧 keyEquals/keyHash 路径）
    private final boolean buildLeft;   // P17：true = build 左（累计）侧、probe 右侧（build 小表）
    private final Operator buildSide;
    private final Operator probeSide;
    private final TupleSchema schema;

    private Map<HashKey, List<Tuple>> build;
    private Tuple probeRow;
    private List<Tuple> matches;
    private int matchIdx;

    private HashJoinOp(Operator left, Operator right, Expression on, int leftKey, int rightKey,
                       Collation keyColl, boolean buildLeft) {
        this.left = left;
        this.right = right;
        this.on = on;
        this.leftKeyIndex = leftKey;
        this.rightKeyIndex = rightKey;
        this.buildLeft = buildLeft;
        this.buildKeyIndex = buildLeft ? leftKey : rightKey;
        this.probeKeyIndex = buildLeft ? rightKey : leftKey;
        this.keyColl = keyColl;
        this.buildSide = buildLeft ? left : right;
        this.probeSide = buildLeft ? right : left;
        this.schema = TupleSchema.concat(left.schema(), right.schema());
    }

    /**
     * 尝试创建哈希连接：ON 为简单等值且左右各解析出一列连接键则返回实例，否则返回 null
     * （调用方回退嵌套循环）。默认 build 右侧。
     */
    public static HashJoinOp tryCreate(Operator left, Operator right, Expression on) {
        return tryCreate(left, right, on, false);
    }

    /**
     * 尝试创建哈希连接（P17）：{@code buildLeft} 指定 build 左（累计）侧、probe 右侧 ——
     * 供优化器「build 小表」选择。其余校验同 {@link #tryCreate(Operator, Operator, Expression)}。
     */
    public static HashJoinOp tryCreate(Operator left, Operator right, Expression on, boolean buildLeft) {
        Resolved r = resolve(left.schema(), right.schema(), on);
        return r == null ? null : new HashJoinOp(left, right, on, r.leftKey, r.rightKey, r.collation, buildLeft);
    }

    /** 连接键解析结果：左右列索引 + 兼容的 collation。 */
    private static final class Resolved {
        final int leftKey;
        final int rightKey;
        final Collation collation;

        Resolved(int leftKey, int rightKey, Collation collation) {
            this.leftKey = leftKey;
            this.rightKey = rightKey;
            this.collation = collation;
        }
    }

    /**
     * 连接键解析 + collation 兼容判定（{@link #tryCreate} 与 Planner 的 EXPLAIN 退化标注共用）：
     * 等值、两侧列引用、各自能解析到左右模式、collation 兼容时返回解析结果；否则 null。
     */
    static Resolved resolve(TupleSchema left, TupleSchema right, Expression on) {
        if (!(on instanceof BinaryExpr)) {
            return null;
        }
        BinaryExpr b = (BinaryExpr) on;
        if (b.op() != TokenType.EQ) {
            return null;
        }
        if (!(b.left() instanceof ColumnRefExpr) || !(b.right() instanceof ColumnRefExpr)) {
            return null;
        }
        ColumnRefExpr l = (ColumnRefExpr) b.left();
        ColumnRefExpr r = (ColumnRefExpr) b.right();
        int leftKey = left.indexOfRef(l);
        int rightKey = right.indexOfRef(r);
        if (leftKey >= 0 && rightKey >= 0) {
            Collation col = joinKeyCollation(left, right, leftKey, rightKey);
            return col == null ? null : new Resolved(leftKey, rightKey, col);
        }
        // 反向：左操作数属于右表，右操作数属于左表
        leftKey = left.indexOfRef(r);
        rightKey = right.indexOfRef(l);
        if (leftKey >= 0 && rightKey >= 0) {
            Collation col = joinKeyCollation(left, right, leftKey, rightKey);
            return col == null ? null : new Resolved(leftKey, rightKey, col);
        }
        return null;
    }

    /**
     * 连接键排序规则（P14）：两侧连接列 collation 一致（同为二进制或同一非二进制）返回之
     * （二进制 → 二进制默认，走旧 keyEquals/keyHash）；一侧二进制一侧 _ci，或两侧非二进制
     * 但不同 → 返回 null（回落嵌套循环）。
     */
    private static Collation joinKeyCollation(TupleSchema left, TupleSchema right, int leftKey, int rightKey) {
        Collation lc = left.col(leftKey).collation;
        Collation rc = right.col(rightKey).collation;
        return collationsCompatible(lc, rc)
                ? (lc.isBinary() ? Collations.binary(CharsetCodec.DEFAULT_CHARSET) : lc)
                : null;
    }

    /**
     * #58：两侧连接键 collation 是否兼容（哈希键单一 collation 语义自洽）——同为二进制、
     * 或同为同名非二进制 → 兼容；一侧二进制一侧非二进制 / 两个不同非二进制 → 不兼容
     * （运行期回落嵌套循环）。供 Planner 在生成 EXPLAIN 时标注「hash→nested」静默退化。
     */
    public static boolean collationsCompatible(Collation lc, Collation rc) {
        if (lc.isBinary() && rc.isBinary()) {
            return true;
        }
        if (lc.isBinary() || rc.isBinary()) {
            return false;
        }
        return lc.name().equals(rc.name());
    }

    @Override
    public void open() {
        buildSide.open();
        build = new HashMap<>();
        Tuple t;
        while ((t = buildSide.next()) != null) {
            HashKey key = new HashKey(t.get(buildKeyIndex), keyColl);
            List<Tuple> bucket = build.get(key);
            if (bucket == null) {
                bucket = new ArrayList<>();
                build.put(key, bucket);
            }
            bucket.add(t);
        }
        buildSide.close();
        probeSide.open();
        probeRow = null;
        matches = null;
    }

    @Override
    public Tuple next() {
        while (true) {
            if (matches == null || matchIdx >= matches.size()) {
                probeRow = probeSide.next();
                if (probeRow == null) {
                    return null;
                }
                matches = build.get(new HashKey(probeRow.get(probeKeyIndex), keyColl));
                matchIdx = 0;
                if (matches == null) {
                    continue; // 无匹配，取下一 probe 行
                }
            }
            Tuple br = matches.get(matchIdx++);
            // 输出恒为 (左行, 右行)：build 左侧 → build 行在左；build 右侧 → probe 行在左
            Tuple combined = buildLeft ? combine(br, probeRow) : combine(probeRow, br);
            if (Values.truthy(ExprEvaluator.eval(on, combined))) {
                return combined;
            }
        }
    }

    @Override
    public void close() {
        left.close();
        right.close();
        build = null;
    }

    @Override
    public TupleSchema schema() {
        return schema;
    }

    private Tuple combine(Tuple l, Tuple r) {
        Object[] vals = new Object[l.size() + r.size()];
        System.arraycopy(l.values(), 0, vals, 0, l.size());
        System.arraycopy(r.values(), 0, vals, l.size(), r.size());
        return new Tuple(schema, vals);
    }

    /** 哈希键：包装单个列值，按连接键语义判等（P14 按连接列 collation）。 */
    private static final class HashKey {
        private final Object value;
        private final Collation collation;

        HashKey(Object value, Collation collation) {
            this.value = value;
            this.collation = collation;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof HashKey && Values.keyEquals(value, ((HashKey) o).value, collation);
        }

        @Override
        public int hashCode() {
            return Values.keyHash(value, collation);
        }
    }
}
