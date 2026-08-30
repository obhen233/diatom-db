package com.github.obhen233.engine;

/**
 * 引擎工厂：每个引擎对应一个工厂，返回该引擎的新实例。
 * <p>
 * 内置引擎在 {@link EngineRegistry} 静态块注册；用户自定义引擎可运行时
 * {@link EngineRegistry#register(String, StorageEngineFactory)}，或写入
 * {@code META-INF/services/} 通过 SPI 自动发现。
 */
public interface StorageEngineFactory {

    /** 引擎名，与 {@link StorageEngine#engineName()} 一致。 */
    String engineName();

    /** 创建引擎实例（尚未 open）。 */
    StorageEngine create();
}
