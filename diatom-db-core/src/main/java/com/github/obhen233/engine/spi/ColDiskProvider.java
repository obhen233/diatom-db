package com.github.obhen233.engine.spi;

import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.column.ColumnDiskEngine;

/**
 * col_disk 引擎内置参考实现（P33）：列式磁盘引擎（P15），binlog（P20）+ 事务 + 表级约束。
 */
public final class ColDiskProvider implements EngineProvider {

    @Override
    public String engineName() {
        return ColumnDiskEngine.ENGINE_NAME;
    }

    @Override
    public EngineCapability capability() {
        return EngineCapability.of(
                EngineCapability.Capability.COLUMN_STORED,
                EngineCapability.Capability.DISK,
                EngineCapability.Capability.TRANSACTIONS,
                EngineCapability.Capability.PERSISTENCE,
                EngineCapability.Capability.BINLOG,
                EngineCapability.Capability.CONSTRAINT);
    }

    @Override
    public StorageEngine create() {
        return ColumnDiskEngine.factory().create();
    }
}
