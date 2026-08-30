package com.github.obhen233.engine.spi;

import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;

/**
 * row_mem 引擎内置参考实现（P33）：行式内存引擎，AOF+快照持久化（P25），
 * 分区表（P26 唯一支持分区）+ 表级约束。
 */
public final class RowMemProvider implements EngineProvider {

    @Override
    public String engineName() {
        return RowMemoryEngine.ENGINE_NAME;
    }

    @Override
    public EngineCapability capability() {
        return EngineCapability.of(
                EngineCapability.Capability.ROW_STORED,
                EngineCapability.Capability.MEMORY,
                EngineCapability.Capability.PERSISTENCE,
                EngineCapability.Capability.PARTITION,
                EngineCapability.Capability.CONSTRAINT);
    }

    @Override
    public StorageEngine create() {
        return RowMemoryEngine.factory().create();
    }
}
