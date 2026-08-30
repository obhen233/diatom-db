package com.github.obhen233.exec.operator;

import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineCapability;
import com.github.obhen233.engine.Filter;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.TupleSchema;
import com.github.obhen233.exec.Values;
import com.github.obhen233.sql.opt.PlanNode;
import com.github.obhen233.type.Schema;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 表扫描算子：顺序全表扫描、主键等值点查（{@code pointKey} 非 null = IndexScan）、或
 * B5-1 #30 二级索引等值点查（{@code indexAccess} 非 null = 索引区间扫描 + 回表，可多行）。
 * <p>
 * 点查时 {@code WHERE pk = const} 已在 {@code Executor} 预检并编码好主键字节；二级索引点查
 * 经 {@link EngineCapability#lookupByIndex}（等值区间扫描 + 主键回表，同值多行）。
 * 行解码按表 schema 逐列转规范化值（{@link Values#decode}），并把来源 {@link Row}
 * 附到 Tuple 供 UPDATE/DELETE 复用原主键与未改列。
 * <p>
 * B1-1 测试钩子：{@link #pointOpens}/{@link #seqOpens} 统计 open 的分流次数，供 DML
 * 点查优化（UPDATE/DELETE 主键等值 WHERE 走点查）的测试断言。
 */
public final class ScanOp implements Operator {

    /** B1-1 测试钩子：主键点查 open 累计次数。 */
    public static final AtomicLong pointOpens = new AtomicLong();
    /** B1-1 测试钩子：顺序全表扫描 open 累计次数。 */
    public static final AtomicLong seqOpens = new AtomicLong();
    /** B5-1 #30 测试钩子：二级索引点查 open 累计次数。 */
    public static final AtomicLong indexOpens = new AtomicLong();

    private final StorageEngine engine;
    private final String table;
    private final Schema tableSchema;
    private final TupleSchema schema;
    private final byte[] pointKey; // 非 null = 主键点查
    private final PlanNode.IndexAccess indexAccess; // 非 null = 二级索引点查

    private Cursor cursor;
    private Row[] pointRows;
    private int pointPos;

    public ScanOp(StorageEngine engine, String table, String alias, Schema tableSchema, byte[] pointKey) {
        this(engine, table, alias, tableSchema, pointKey, null);
    }

    /** B5-1 #30：携带二级索引访问路径（indexAccess 非 null 时 pointKey 须为 null）。 */
    public ScanOp(StorageEngine engine, String table, String alias, Schema tableSchema,
                  byte[] pointKey, PlanNode.IndexAccess indexAccess) {
        this.engine = engine;
        this.table = table;
        this.tableSchema = tableSchema;
        this.pointKey = pointKey;
        this.indexAccess = indexAccess;
        List<TupleSchema.Col> cols = new ArrayList<>(tableSchema.columnCount());
        for (Schema.Column c : tableSchema.columns()) {
            cols.add(new TupleSchema.Col(alias, c.name(), c.type(), c.charset(), c.collation()));
        }
        this.schema = new TupleSchema(cols);
    }

    @Override
    public void open() {
        if (pointKey != null) {
            pointOpens.incrementAndGet();
            Row r = engine.get(table, new PK(pointKey));
            pointRows = r == null ? new Row[0] : new Row[]{r};
            pointPos = 0;
            cursor = null;
        } else if (indexAccess != null) {
            indexOpens.incrementAndGet();
            List<Row> rows = EngineCapability.of(engine)
                    .lookupByIndex(table, indexAccess.indexName, indexAccess.value);
            pointRows = rows.toArray(new Row[rows.size()]);
            pointPos = 0;
            cursor = null;
        } else {
            seqOpens.incrementAndGet();
            cursor = engine.scan(table, Filter.all());
            pointRows = null;
        }
    }

    @Override
    public Tuple next() {
        if (pointKey != null || indexAccess != null) {
            if (pointPos < pointRows.length) {
                return toTuple(pointRows[pointPos++]);
            }
            return null;
        }
        while (cursor != null && cursor.next()) {
            return toTuple(cursor.row());
        }
        return null;
    }

    @Override
    public void close() {
        if (cursor != null) {
            cursor.close();
            cursor = null;
        }
    }

    @Override
    public TupleSchema schema() {
        return schema;
    }

    private Tuple toTuple(Row row) {
        Object[] vals = new Object[tableSchema.columnCount()];
        for (int i = 0; i < vals.length; i++) {
            Schema.Column c = tableSchema.column(i);
            vals[i] = Values.decode(c.type(), row.get(i), c.charset());
        }
        return new Tuple(schema, vals, row);
    }
}
