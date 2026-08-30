package com.github.obhen233.engine.spi;

import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.shard.ShardedEngine;

/**
 * sharded 分片引擎内置参考实现（P18-B）：SQL 透明分片（SHARD BY 主键哈希路由），
 * 统一 binlog + 分片目录持久化。
 */
public final class ShardedProvider implements EngineProvider {

    @Override
    public String engineName() {
        return ShardedEngine.ENGINE_NAME;
    }

    @Override
    public EngineCapability capability() {
        return EngineCapability.of(
                EngineCapability.Capability.ROW_STORED,
                EngineCapability.Capability.DISK,
                EngineCapability.Capability.PERSISTENCE,
                EngineCapability.Capability.BINLOG,
                EngineCapability.Capability.CONSTRAINT,
                EngineCapability.Capability.SHARDING);
    }

    @Override
    public StorageEngine create() {
        return ShardedEngine.factory().create();
    }
}
