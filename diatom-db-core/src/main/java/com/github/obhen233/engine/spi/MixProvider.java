package com.github.obhen233.engine.spi;

import com.github.obhen233.engine.MixStorageEngine;
import com.github.obhen233.engine.StorageEngine;

/**
 * mix 引擎内置参考实现（P33）：混合模式路由协调器（P24），行/列 × mem/disk 四子引擎共存，
 * 共享 binlog（P20）。能力 = 四子引擎能力的并集。
 */
public final class MixProvider implements EngineProvider {

    @Override
    public String engineName() {
        return MixStorageEngine.ENGINE_NAME;
    }

    @Override
    public EngineCapability capability() {
        return EngineCapability.of(
                EngineCapability.Capability.ROW_STORED,
                EngineCapability.Capability.COLUMN_STORED,
                EngineCapability.Capability.MEMORY,
                EngineCapability.Capability.DISK,
                EngineCapability.Capability.TRANSACTIONS,
                EngineCapability.Capability.PERSISTENCE,
                EngineCapability.Capability.BINLOG,
                EngineCapability.Capability.INDEX,
                EngineCapability.Capability.PARTITION,
                EngineCapability.Capability.CONSTRAINT);
    }

    @Override
    public StorageEngine create() {
        return MixStorageEngine.spiCreate();
    }
}
