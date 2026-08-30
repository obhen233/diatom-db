package com.github.obhen233.engine.tsdb;

import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.spi.EngineCapability;
import com.github.obhen233.engine.spi.EngineProvider;

/**
 * 时序引擎 Provider（{@code tsdb}，P34 时序任务）：经 {@code META-INF/services/...EngineProvider}
 * 被 ServiceLoader 自动发现并注册进 {@link com.github.obhen233.engine.EngineRegistry}。
 * <p>
 * 能力声明：行式 + 内存 + 持久化（AOF）+ 追加写优化（时间序索引）+ 保留策略/降采样
 * （P33 预留、P34 兑现的 {@link EngineCapability.Capability#APPEND_ONLY} /
 * {@link EngineCapability.Capability#RETENTION_POLICY} 扩展位）。
 */
public final class TsdbProvider implements EngineProvider {

    @Override
    public String engineName() {
        return TsdbEngine.ENGINE_NAME;
    }

    @Override
    public EngineCapability capability() {
        return EngineCapability.of(
                EngineCapability.Capability.ROW_STORED,
                EngineCapability.Capability.MEMORY,
                EngineCapability.Capability.PERSISTENCE,
                EngineCapability.Capability.APPEND_ONLY,
                EngineCapability.Capability.RETENTION_POLICY);
    }

    @Override
    public StorageEngine create() {
        return new TsdbEngine();
    }

    @Override
    public String comment() {
        return "tsdb append-optimized time-series engine (retention + downsampling)";
    }
}
