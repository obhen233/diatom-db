package com.github.obhen233.sql.opt;

import com.github.obhen233.engine.EngineCapability;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.type.Schema;

import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 统计信息（P17）：从引擎能力读取行数 / 代价并缓存；{@link #invalidate()} 供 ANALYZE / DDL
 * 触发失效。统计版本号自增，避免陈旧统计被长期复用。
 */
public final class StatManager {

    private final EngineCapability cap;
    private final ConcurrentHashMap<String, Long> rowCache = new ConcurrentHashMap<>();
    private final AtomicLong version = new AtomicLong();

    public StatManager(EngineCapability cap) {
        this.cap = cap;
    }

    /** 表估计行数（缓存；无统计时用引擎 rowCount 兜底）。 */
    public long rowCount(String table) {
        return rowCache.computeIfAbsent(table.toLowerCase(Locale.ROOT), cap::estimatedRowCount);
    }

    /** 表扫描代价。 */
    public long scanCost(String table) {
        return cap.estimatedScanCost(table);
    }

    /** 表上列是否有索引。 */
    public boolean hasIndex(String table, String column) {
        return cap.hasIndex(table, column);
    }

    /** B5-1 #30：表上列的二级索引名（无则 null）。 */
    public String indexNameFor(String table, String column) {
        return cap.indexNameFor(table, column);
    }

    /** B5-1 #20：列去重值数估计（-1 = 未知；主键列恒 = 行数）。 */
    public long distinctValues(String table, String column) {
        return cap.estimatedDistinctValues(table, column);
    }

    /**
     * B5-1 #20：谓词「col = const」的列去重值数；非等值 / 列不可解析 / NDV 未知返回 null。
     * 供选择性估计（{@link CostModel#selectivity(Expression, Long)}）用。
     */
    public Long ndvFor(Expression predicate, String table, String alias, Schema schema) {
        ColumnRefExpr col = Rule.eqConstColumn(predicate, alias);
        if (col == null || schema.indexOf(col.column()) < 0) {
            return null;
        }
        long ndv = distinctValues(table, col.column());
        return ndv > 0 ? ndv : null;
    }

    /** 统计版本号（ANALYZE / DDL 后自增）。 */
    public long version() {
        return version.get();
    }

    /** 清空缓存（ANALYZE 或 DDL 后调用）。 */
    public void invalidate() {
        rowCache.clear();
        version.incrementAndGet();
    }
}
