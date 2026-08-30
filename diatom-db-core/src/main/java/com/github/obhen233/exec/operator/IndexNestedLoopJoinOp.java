package com.github.obhen233.exec.operator;

import com.github.obhen233.engine.EngineCapability;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.exec.ExprEvaluator;
import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.TupleSchema;
import com.github.obhen233.exec.Values;
import com.github.obhen233.sql.TokenType;
import com.github.obhen233.sql.ast.BinaryExpr;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.type.Schema;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 索引嵌套循环连接（P17）：外层逐行 → 用连接键编码内表探测键 → 引擎点查。
 * <ul>
 *   <li>主键探针：{@code StorageEngine#get}（主键唯一，每外层行至多命中一行）；</li>
 *   <li>B5-1 #30 二级索引探针：{@code EngineCapability#lookupByIndex}（等值区间扫描 + 回表，
 *       同值可多行；内层 {@code innerIndexName} 非 null 时启用）。</li>
 * </ul>
 * ON 的完整表达式仍作后置过滤（防御类型 / 编码偏差）；连接键编码失败（类型不兼容）视为无匹配跳过。
 * B5-1 #30：内表下推过滤 {@code innerFilters} 在命中后逐条校验（INDEX_NLJ 不消费右 ScanNode，
 * 下推谓词须在此显式应用，否则语义丢失）。
 */
public final class IndexNestedLoopJoinOp implements Operator {

    /** B5-1 #30 测试钩子：二级索引探针累计次数。 */
    public static final AtomicLong indexProbes = new AtomicLong();

    private final Operator outer;
    private final StorageEngine engine;
    private final EngineCapability cap; // 引擎索引能力（探测用；构造时解析一次）
    private final String innerTable;
    private final Schema innerSchema;
    private final Schema.Column innerKey;
    private final String innerIndexName; // null = 主键探针
    private final List<Expression> innerFilters;
    private final Expression on;
    private final int outerKeyIndex;
    private final TupleSchema schema;

    private Tuple outerRow;
    private List<Row> innerRows = Collections.emptyList(); // 当前外层行探针命中（主键探针至多 1；二级索引探针可多行）
    private int innerPos;

    public IndexNestedLoopJoinOp(Operator outer, StorageEngine engine, String innerTable,
                                 String innerAlias, Schema innerSchema, String innerKeyColumn,
                                 String innerIndexName, List<Expression> innerFilters,
                                 Expression on) {
        this.outer = outer;
        this.engine = engine;
        this.cap = EngineCapability.of(engine);
        this.innerTable = innerTable;
        this.innerSchema = innerSchema;
        int keyIdx = innerSchema.indexOf(innerKeyColumn);
        if (keyIdx < 0) {
            throw new IllegalArgumentException("no key column '" + innerKeyColumn + "' in table " + innerTable);
        }
        this.innerKey = innerSchema.column(keyIdx);
        this.innerIndexName = innerIndexName;
        this.innerFilters = innerFilters == null ? java.util.Collections.<Expression>emptyList() : innerFilters;
        this.on = on;
        this.outerKeyIndex = resolveOuterKey(outer.schema(), on);
        if (outerKeyIndex < 0) {
            throw new IllegalArgumentException("cannot resolve outer join key in: " + on);
        }
        List<TupleSchema.Col> cols = new ArrayList<>(outer.schema().cols());
        for (Schema.Column c : innerSchema.columns()) {
            cols.add(new TupleSchema.Col(innerAlias, c.name(), c.type(), c.charset(), c.collation()));
        }
        this.schema = new TupleSchema(cols);
    }

    /** 在 ON 中解析属于外层的关系列索引（两列各试一侧；歧义列视作不可解析）。 */
    private static int resolveOuterKey(TupleSchema outerSchema, Expression on) {
        if (!(on instanceof BinaryExpr)) {
            return -1;
        }
        BinaryExpr b = (BinaryExpr) on;
        if (b.op() != TokenType.EQ) {
            return -1;
        }
        if (!(b.left() instanceof ColumnRefExpr) || !(b.right() instanceof ColumnRefExpr)) {
            return -1;
        }
        int li = outerSchema.indexOfRef((ColumnRefExpr) b.left());
        return li >= 0 ? li : outerSchema.indexOfRef((ColumnRefExpr) b.right());
    }

    @Override
    public void open() {
        outer.open();
        outerRow = null;
        innerRows = Collections.emptyList();
        innerPos = 0;
    }

    @Override
    public Tuple next() {
        while (true) {
            while (innerPos >= innerRows.size()) {
                // 当前外层行命中已消费完 → 取下一外层行并探测（主键探针至多 1 行；二级索引探针同值可多行）
                outerRow = outer.next();
                if (outerRow == null) {
                    return null;
                }
                innerRows = probe(outerRow);
                innerPos = 0;
            }
            Tuple combined = combine(outerRow, innerRows.get(innerPos++));
            if (passes(combined)) {
                return combined;
            }
        }
    }

    /** 探测当前外层行的内表命中；NULL 连接键 / 编码失败 / 无命中返回空列表。 */
    private List<Row> probe(Tuple outer) {
        Object keyVal = outer.get(outerKeyIndex);
        if (keyVal == null) {
            return Collections.emptyList(); // NULL 连接键不匹配
        }
        byte[] keyBytes;
        try {
            keyBytes = Values.encode(innerKey.type(), keyVal, innerKey.charset());
        } catch (RuntimeException e) {
            return Collections.emptyList(); // 类型不兼容 → 无匹配
        }
        if (innerIndexName != null) {
            indexProbes.incrementAndGet();
            // 计划选中索引探针即保证引擎支持（cap.indexNameFor 非 null）；I/O 失败如实上抛（同主键探针路径）
            return cap.lookupByIndex(innerTable, innerIndexName, keyBytes);
        }
        Row row = engine.get(innerTable, new PK(keyBytes));
        return row == null ? Collections.<Row>emptyList() : Collections.singletonList(row);
    }

    /** ON 谓词 + 内表下推过滤逐条校验。 */
    private boolean passes(Tuple combined) {
        if (on != null && !Values.truthy(ExprEvaluator.eval(on, combined))) {
            return false;
        }
        for (Expression f : innerFilters) {
            if (!Values.truthy(ExprEvaluator.eval(f, combined))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void close() {
        outer.close();
        outerRow = null;
        innerRows = Collections.emptyList();
        innerPos = 0;
    }

    @Override
    public TupleSchema schema() {
        return schema;
    }

    private Tuple combine(Tuple l, Row innerRow) {
        Object[] vals = new Object[l.size() + innerSchema.columnCount()];
        System.arraycopy(l.values(), 0, vals, 0, l.size());
        for (int i = 0; i < innerSchema.columnCount(); i++) {
            Schema.Column c = innerSchema.column(i);
            vals[l.size() + i] = Values.decode(c.type(), innerRow.get(i), c.charset());
        }
        return new Tuple(schema, vals); // 连接行无来源 Row
    }
}
