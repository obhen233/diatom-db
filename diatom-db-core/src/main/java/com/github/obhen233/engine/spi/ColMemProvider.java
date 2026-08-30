package com.github.obhen233.engine.spi;

import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.column.ColumnMemoryEngine;

/**
 * col_mem 引擎内置参考实现（P33）：列式内存引擎（P15），P25 持久化 + 表级约束。
 */
public final class ColMemProvider implements EngineProvider {

    @Override
    public String engineName() {
        return ColumnMemoryEngine.ENGINE_NAME;
    }

    @Override
    public EngineCapability capability() {
        return EngineCapability.of(
                EngineCapability.Capability.COLUMN_STORED,
                EngineCapability.Capability.MEMORY,
                EngineCapability.Capability.PERSISTENCE,
                EngineCapability.Capability.CONSTRAINT);
    }

    @Override
    public StorageEngine create() {
        return ColumnMemoryEngine.factory().create();
    }
}
