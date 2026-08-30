package com.github.obhen233.jdbc;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.EngineRegistry;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowMvccEngine;
import com.github.obhen233.exec.Executor;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

/**
 * 嵌入式引擎共享注册表：按 (规范化 dbPath, engineName) 共享同一个引擎实例 + Executor，
 * 使多个 JDBC 连接（含上层连接池）指向同一数据目录时看到同一份数据——不会因各自创建
 * 引擎而内存数据分叉（row_mvcc）或 AOF/WAL/catalog 文件互相竞争损坏（磁盘引擎）。
 * <p>
 * 与网络层「一引擎 + 一共享 Executor + 每会话独立事务上下文」模型对齐：每连接经
 * {@code SessionScopedEngine.runInSession} 绑定自己的事务上下文与会话状态，互不干扰。
 * <p>
 * 引用计数：最后一个连接关闭时关闭共享 Executor 与引擎（内存引擎随后丢数据，持久引擎
 * 落盘）。本类仅当 URL 走嵌入式分支时才被加载，薄远程 jar 永不触碰（惰性类加载）。
 */
final class EmbeddedBackendManager {

    private static final Map<String, Holder> HOLDERS = new HashMap<>();

    private EmbeddedBackendManager() {
    }

    /** 持有一个共享引擎/Executor 的租约（引用计数 +1）。 */
    static Lease acquire(String dbPath, String engineName) throws SQLException {
        try {
            Path p = (dbPath == null || dbPath.trim().isEmpty())
                    ? java.nio.file.Paths.get(".").toAbsolutePath().resolve("diatomdb-data")
                    : java.nio.file.Paths.get(dbPath);
            java.nio.file.Files.createDirectories(p);
            String name = (engineName == null || engineName.trim().isEmpty())
                    ? RowMvccEngine.ENGINE_NAME : engineName.trim();
            String key = p.toAbsolutePath().normalize().toString() + '\u0000' + name;
            synchronized (EmbeddedBackendManager.class) {
                Holder h = HOLDERS.get(key);
                if (h == null) {
                    h = new Holder();
                    try {
                        h.engine = EngineRegistry.create(name, EngineContext.of(p));
                        h.executor = new Executor(h.engine);
                    } catch (Exception e) {
                        if (h.engine != null) {
                            try {
                                h.engine.close();
                            } catch (IOException ignore) {
                                // 打开失败时的最佳努力清理
                            }
                        }
                        throw e;
                    }
                    HOLDERS.put(key, h);
                }
                h.refs++;
                return new Lease(key, h);
            }
        } catch (Exception e) {
            throw new SQLException("failed to open embedded diatom database: "
                    + (e.getMessage() == null ? e.toString() : e.getMessage()), e);
        }
    }

    /** 归还租约（引用计数 -1）；归零时关闭共享 Executor + 引擎。 */
    static void release(Lease lease) {
        synchronized (EmbeddedBackendManager.class) {
            Holder h = lease.holder;
            h.refs--;
            if (h.refs <= 0) {
                HOLDERS.remove(lease.key);
                h.executor.close();
                try {
                    h.engine.close();
                } catch (IOException ignore) {
                    // 最后关闭尽力而为：引擎 close 失败无可恢复路径
                }
            }
        }
    }

    static final class Holder {
        StorageEngine engine;
        Executor executor;
        int refs;
    }

    static final class Lease {
        final String key;
        final Holder holder;

        Lease(String key, Holder holder) {
            this.key = key;
            this.holder = holder;
        }
    }
}
