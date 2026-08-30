package com.github.obhen233.engine;

import java.util.List;

/**
 * 引擎能力与代价接口（P17）：为优化器提供统计信息与索引探测能力（对齐执行计划 §18.4）。
 * <p>
 * 默认适配 {@link #of(StorageEngine)} 从标准 {@link StorageEngine} 接口推导（行数 / 主键索引）；
 * 引擎可自行实现本接口覆写（如 row_disk 暴露二级索引）。
 */
public interface EngineCapability {

    /** 表上指定列是否有索引（主键或二级索引）。 */
    boolean hasIndex(String table, String column);

    /** 表估计行数（无 ANALYZE 统计时用引擎 {@link StorageEngine#rowCount} 兜底）。 */
    long estimatedRowCount(String table);

    /** 全表扫描代价估计（I/O+CPU，单位「行处理量」；long 避免浮点误差）。 */
    long estimatedScanCost(String table);

    /**
     * B5-1 #30：表上列的二级索引名；列无二级索引（含主键列——主键走聚簇 {@code get}）返回 null。
     * 优化器据此把「非主键列等值 + 该列有二级索引」下推为二级索引访问路径。
     */
    default String indexNameFor(String table, String column) {
        return null;
    }

    /**
     * B5-1 #30：二级索引等值查找 + 回表（返回该列值 == value 的全部行；同值多行、NULL 不入索引）。
     * {@code indexName} 来自 {@link #indexNameFor}；列上无该二级索引抛 {@link UnsupportedOperationException}。
     */
    default List<Row> lookupByIndex(String table, String indexName, byte[] value) {
        throw new UnsupportedOperationException(
                "secondary index lookup not supported by engine");
    }

    /**
     * B5-1 #20：列去重值数（NDV）估计，供优化器把等值谓词选择性从硬编码 0.1 换成 1/NDV。
     * 返回 -1 = 未知（调用方回退默认启发）；主键列恒等于行数（唯一）。
     * 实现方只对便宜来源给估计（如二级索引扫描），非索引列返回 -1 避免全表扫。
     */
    default long estimatedDistinctValues(String table, String column) {
        return -1L;
    }

    /** 适配：引擎实现本接口则直接使用，否则包默认适配器。 */
    static EngineCapability of(StorageEngine engine) {
        if (engine instanceof EngineCapability) {
            return (EngineCapability) engine;
        }
        return new DefaultEngineCapability(engine);
    }
}
