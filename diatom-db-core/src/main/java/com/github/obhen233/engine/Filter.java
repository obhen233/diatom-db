package com.github.obhen233.engine;

/**
 * 行过滤谓词：扫描时对每行判定是否保留。
 * <p>
 * 提供 {@link #all()} 常量；列级比较由 SQL 执行层（P8）构造具体实现。
 */
public interface Filter {

    /** 该行是否匹配。 */
    boolean matches(Row row);

    /** 恒真过滤器（全表扫描）。 */
    static Filter all() {
        return row -> true;
    }
}
