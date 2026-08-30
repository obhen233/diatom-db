package com.github.obhen233.engine.spi;

import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowMvccEngine;

/**
 * row_mvcc 引擎内置参考实现（P33）：行式内存 MVCC 引擎（P9，快照隔离 + 行锁），
 * P25 持久化 + 表级约束。
 */
public final class RowMvccProvider implements EngineProvider {

    @Override
    public String engineName() {
        return RowMvccEngine.ENGINE_NAME;
    }

    @Override
    public EngineCapability capability() {
        return EngineCapability.of(
                EngineCapability.Capability.ROW_STORED,
                EngineCapability.Capability.MEMORY,
                EngineCapability.Capability.TRANSACTIONS,
                EngineCapability.Capability.MVCC,
                EngineCapability.Capability.PERSISTENCE,
                EngineCapability.Capability.CONSTRAINT);
    }

    @Override
    public StorageEngine create() {
        return RowMvccEngine.factory().create();
    }
}
