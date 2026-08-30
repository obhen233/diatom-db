package com.github.obhen233.engine.spi.example;

import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.spi.EngineCapability;
import com.github.obhen233.engine.spi.EngineProvider;

/**
 * P33 SPI 示例引擎 Provider（{@code hash_mem}）：经 {@code META-INF/services/...EngineProvider}
 * 被 ServiceLoader 自动发现并注册进 {@link com.github.obhen233.engine.EngineRegistry}，
 * 证明第三方引擎「入 classpath 即插即用」。
 */
public final class HashMemProvider implements EngineProvider {

    @Override
    public String engineName() {
        return HashMemEngine.ENGINE_NAME;
    }

    @Override
    public EngineCapability capability() {
        return EngineCapability.of(
                EngineCapability.Capability.ROW_STORED,
                EngineCapability.Capability.MEMORY,
                EngineCapability.Capability.CONSTRAINT);
    }

    @Override
    public StorageEngine create() {
        return HashMemEngine.factory().create();
    }
}
