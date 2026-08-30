package com.github.obhen233.engine;

import com.github.obhen233.type.Schema;

/**
 * 默认能力适配器：从标准 {@link StorageEngine} 接口推导统计信息与索引能力。
 * <p>
 * 主键列视为有索引（引擎点查/聚簇索引通用）；二级索引不可见，需引擎实现
 * {@link EngineCapability} 覆写 {@link #hasIndex}。
 */
final class DefaultEngineCapability implements EngineCapability {

    private final StorageEngine engine;

    DefaultEngineCapability(StorageEngine engine) {
        this.engine = engine;
    }

    @Override
    public boolean hasIndex(String table, String column) {
        Schema s = engine.schema(table);
        if (s == null || column == null) {
            return false;
        }
        return s.hasPrimaryKey()
                && s.column(s.primaryKeyIndex()).name().equalsIgnoreCase(column);
    }

    @Override
    public long estimatedRowCount(String table) {
        return engine.rowCount(table);
    }

    @Override
    public long estimatedScanCost(String table) {
        return Math.max(1L, estimatedRowCount(table));
    }

    /** 主键列去重值数恒等于行数（唯一）；非主键列无统计回退 -1（未知）。 */
    @Override
    public long estimatedDistinctValues(String table, String column) {
        if (column == null) {
            return -1L;
        }
        Schema s = engine.schema(table);
        if (s == null || !s.hasPrimaryKey()) {
            return -1L;
        }
        if (s.column(s.primaryKeyIndex()).name().equalsIgnoreCase(column)) {
            return Math.max(1L, engine.rowCount(table));
        }
        return -1L;
    }
}
