package com.github.obhen233.engine.spi;

import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;

/**
 * row_disk 引擎内置参考实现（P33）：行式磁盘引擎，聚簇索引 + WAL（P5/P6），
 * 二级索引（P22）、binlog（P20）、事务。
 */
public final class RowDiskProvider implements EngineProvider {

    @Override
    public String engineName() {
        return RowDiskEngine.ENGINE_NAME;
    }

    @Override
    public EngineCapability capability() {
        return EngineCapability.of(
                EngineCapability.Capability.ROW_STORED,
                EngineCapability.Capability.DISK,
                EngineCapability.Capability.TRANSACTIONS,
                EngineCapability.Capability.PERSISTENCE,
                EngineCapability.Capability.BINLOG,
                EngineCapability.Capability.INDEX,
                EngineCapability.Capability.CONSTRAINT);
    }

    @Override
    public StorageEngine create() {
        return RowDiskEngine.factory().create();
    }
}
