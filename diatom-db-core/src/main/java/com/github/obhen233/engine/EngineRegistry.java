package com.github.obhen233.engine;

import com.github.obhen233.engine.spi.ColDiskProvider;
import com.github.obhen233.engine.spi.ColMemProvider;
import com.github.obhen233.engine.spi.EngineCapability;
import com.github.obhen233.engine.spi.EngineProvider;
import com.github.obhen233.engine.spi.MixProvider;
import com.github.obhen233.engine.spi.RowDiskProvider;
import com.github.obhen233.engine.spi.RowMemProvider;
import com.github.obhen233.engine.spi.RowMvccProvider;
import com.github.obhen233.engine.spi.ShardedProvider;
import com.github.obhen233.common.Log;
import org.slf4j.Logger;

import java.io.IOException;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 引擎注册中心（P33）：按引擎名创建引擎实例（对齐 db.md §17.3）。
 * <p>
 * 注册途径：内置引擎经 {@code META-INF/services/...EngineProvider} SPI 自动发现 + 静态预注册
 * （P33：六大引擎 + 分片引擎统一经 {@link EngineProvider} 注册，行为与旧
 * {@link StorageEngineFactory} 注册等价）；用户自定义引擎可运行时
 * {@link #register(String, StorageEngineFactory)} / {@link #registerProvider(EngineProvider)}，
 * 或放入 {@code META-INF/services/} 由 ServiceLoader 扫描（失败静默忽略）。
 */
public final class EngineRegistry {

    private static final Logger LOG = Log.get(EngineRegistry.class);
    private static final ConcurrentHashMap<String, EngineProvider> ENGINES = new ConcurrentHashMap<>();

    static {
        // SPI 自动发现（P33：EngineProvider；第三方 jar 入 classpath 即被扫描）
        try {
            for (EngineProvider provider : ServiceLoader.load(EngineProvider.class)) {
                registerProvider(provider);
                LOG.info("registered engine via SPI: {}", provider.engineName());
            }
        } catch (Throwable t) {
            LOG.warn("SPI engine discovery skipped: {}", t.toString());
        }
        // 内置引擎（P33：Provider 注册；行为零回归）
        registerProvider(new RowMemProvider());
        registerProvider(new RowDiskProvider());
        registerProvider(new RowMvccProvider());
        registerProvider(new ColMemProvider());
        registerProvider(new ColDiskProvider());
        registerProvider(new MixProvider());
        registerProvider(new ShardedProvider());
    }

    private EngineRegistry() {
    }

    /** 运行时注册（用户自定义引擎；同名覆盖）。 */
    public static void register(String name, StorageEngineFactory factory) {
        if (name == null || name.isEmpty() || factory == null) {
            throw new IllegalArgumentException("engine name and factory must be non-null");
        }
        registerProvider(new EngineProvider() {
            @Override
            public String engineName() {
                return name;
            }

            @Override
            public EngineCapability capability() {
                return EngineCapability.NONE;
            }

            @Override
            public StorageEngine create() {
                return factory.create();
            }
        });
    }

    /** 运行时注册（P33：直接注册 {@link EngineProvider}；同名覆盖）。 */
    public static void registerProvider(EngineProvider provider) {
        if (provider == null || provider.engineName() == null || provider.engineName().isEmpty()) {
            throw new IllegalArgumentException("engine provider must be non-null with a non-empty name");
        }
        ENGINES.put(provider.engineName(), provider);
    }

    /** 按引擎名创建并 open 一个实例；未知引擎抛 {@link IllegalArgumentException}。 */
    public static StorageEngine create(String name, EngineContext ctx) throws IOException {
        EngineProvider provider = ENGINES.get(name);
        if (provider == null) {
            throw new IllegalArgumentException("Unknown engine: " + name);
        }
        StorageEngine engine = provider.create();
        engine.open(ctx);
        return engine;
    }

    /** 引擎 Provider（P33）：未注册返回 null。 */
    public static EngineProvider provider(String name) {
        return ENGINES.get(name);
    }

    /** 引擎能力声明（P33）：未注册抛 {@link IllegalArgumentException}。 */
    public static EngineCapability capability(String name) {
        EngineProvider p = ENGINES.get(name);
        if (p == null) {
            throw new IllegalArgumentException("Unknown engine: " + name);
        }
        return p.capability();
    }

    /** 已注册引擎名集合。 */
    public static Set<String> engineNames() {
        return ENGINES.keySet();
    }

    /** 是否已注册某引擎。 */
    public static boolean isRegistered(String name) {
        return ENGINES.containsKey(name);
    }
}
