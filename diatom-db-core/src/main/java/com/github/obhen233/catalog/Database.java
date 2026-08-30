package com.github.obhen233.catalog;

import com.github.obhen233.config.DbMode;

/**
 * 库元数据（P28）：{@code CREATE DATABASE name [DEFAULT ENGINE=...] [DB_MODE row|column|mix]}。
 * <p>
 * {@code mode} 决定库内允许的引擎（行式/列式/混合，按库生效）；{@code defaultEngine} 为
 * 库默认引擎名（可为 null = 由 {@code DbManager} 按模式取缺省）。两者都持久化于
 * {@code databases.bin}。
 */
public final class Database {

    private final String name;
    private final DbMode mode;
    private final String defaultEngine;

    public Database(String name, DbMode mode, String defaultEngine) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("database name must be non-null");
        }
        this.name = name;
        this.mode = mode;
        this.defaultEngine = defaultEngine;
    }

    public String name() {
        return name;
    }

    /** 库模式（永不 null；未显式指定时派生自根引擎）。 */
    public DbMode mode() {
        return mode;
    }

    /** 库默认引擎名；可为 null = 由模式取缺省。 */
    public String defaultEngine() {
        return defaultEngine;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("Database ").append(name);
        if (mode != null) {
            sb.append(" mode=").append(mode.name().toLowerCase(java.util.Locale.ROOT));
        }
        if (defaultEngine != null) {
            sb.append(" engine=").append(defaultEngine);
        }
        return sb.toString();
    }
}
