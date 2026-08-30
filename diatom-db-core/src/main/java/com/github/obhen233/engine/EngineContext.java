package com.github.obhen233.engine;

import com.github.obhen233.backup.BinlogManager;
import com.github.obhen233.common.Config;
import com.github.obhen233.storage.buffer.BufferPool;

import java.nio.file.Path;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 引擎上下文：{@link StorageEngine#open(EngineContext)} 时传入的初始化参数，
 * 提供引擎需要的基础服务（对齐 db.md §17.2）。
 * <p>
 * 当前仅实现 row_mem 需要的最小集：{@code dbPath} + {@code config}；{@code bufferPool}
 * 与 {@code scheduler} 可选（磁盘引擎 / 后台任务后续接入）。
 */
public final class EngineContext {

    private final Path dbPath;
    private final Config config;
    private final BufferPool bufferPool;
    private final ScheduledExecutorService scheduler;
    private final BinlogManager binlogManager;

    private EngineContext(Builder b) {
        this.dbPath = b.dbPath;
        this.config = b.config != null ? b.config : new Config();
        this.bufferPool = b.bufferPool;
        this.scheduler = b.scheduler;
        this.binlogManager = b.binlogManager;
    }

    /** 仅数据目录的最小上下文。 */
    public static EngineContext of(Path dbPath) {
        return new Builder().dbPath(dbPath).build();
    }

    public Path dbPath() {
        return dbPath;
    }

    public Config config() {
        return config;
    }

    /** 可能为 null（内存引擎不依赖）。 */
    public BufferPool bufferPool() {
        return bufferPool;
    }

    /** 可能为 null（未提供后台调度器时不做定时任务）。 */
    public ScheduledExecutorService scheduler() {
        return scheduler;
    }

    /**
     * 共享 binlog 管理器（P20）：非空时引擎把已提交变更写入此实例而非自建；
     * 供 mix 协调器把同一 binlog 下发给各磁盘子引擎。可能为 null（未启用 binlog / 单引擎自建）。
     */
    public BinlogManager binlogManager() {
        return binlogManager;
    }

    /** 构建器：字段可选，仅 {@code dbPath} 必填。 */
    public static final class Builder {
        private Path dbPath;
        private Config config;
        private BufferPool bufferPool;
        private ScheduledExecutorService scheduler;
        private BinlogManager binlogManager;

        public Builder dbPath(Path p) {
            this.dbPath = p;
            return this;
        }

        public Builder config(Config c) {
            this.config = c;
            return this;
        }

        public Builder bufferPool(BufferPool p) {
            this.bufferPool = p;
            return this;
        }

        public Builder scheduler(ScheduledExecutorService s) {
            this.scheduler = s;
            return this;
        }

        public Builder binlogManager(BinlogManager b) {
            this.binlogManager = b;
            return this;
        }

        public EngineContext build() {
            if (dbPath == null) {
                throw new IllegalStateException("dbPath is required");
            }
            return new EngineContext(this);
        }
    }
}
