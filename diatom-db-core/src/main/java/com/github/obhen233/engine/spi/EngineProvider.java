package com.github.obhen233.engine.spi;

import com.github.obhen233.engine.StorageEngine;

/**
 * 核心引擎 SPI（P33）：第三方引擎只需实现本接口即可被 {@link com.github.obhen233.engine.EngineRegistry}
 * 接纳（类比 MySQL InnoDB/MyISAM handler）。接口只依赖 JDK + {@link StorageEngine}（byte[] 行模型），
 * 不依赖 diatom 内部实现，故外部引擎 jar 可独立编译。
 * <p>
 * 注册途径：{@code META-INF/services/com.github.obhen233.engine.spi.EngineProvider} 由 ServiceLoader
 * 自动发现（入 classpath 即接入），或运行时 {@code EngineRegistry.register(EngineProvider)}。
 * 六大内置引擎为参考实现（见 {@code engine/spi/} 各 Provider）；时序引擎为后续任务。
 */
public interface EngineProvider {

    /** 引擎名（小写规范；与 {@link StorageEngine#engineName()} 一致）。 */
    String engineName();

    /** 引擎能力声明矩阵（行式/列式、内存/磁盘、事务、binlog、持久化、索引、分区、约束…）。 */
    EngineCapability capability();

    /** 创建引擎实例（尚未 open；由 {@code EngineRegistry.create} 负责 open）。 */
    StorageEngine create();

    /** 引擎描述（SHOW ENGINES 的 Comment 列）；默认返回引擎名。 */
    default String comment() {
        return engineName() + " storage engine";
    }
}
