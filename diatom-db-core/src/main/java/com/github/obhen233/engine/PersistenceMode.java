package com.github.obhen233.engine;

import java.util.Locale;

/**
 * P25 内存引擎持久化模式（对齐 Redis RDB / AOF 双开关）：
 * <ul>
 *   <li>{@link #NONE} — 纯内存：不写 AOF 不写快照，重启即失（表不落盘、不恢复）；</li>
 *   <li>{@link #SNAPSHOT} — RDB 式：仅按定时/变更数全量快照，不写 AOF；崩溃丢失距上次快照的变更；</li>
 *   <li>{@link #AOF} — 仅追加日志：每次写追加 AOF，checkpoint 只强制落盘（不写快照不截断），重启全量重放；</li>
 *   <li>{@link #BOTH} — 快照 + AOF（默认）：AOF 常开 + 可选定时快照，checkpoint = 快照 + 截断 AOF（LSN 水位剪枝）。</li>
 * </ul>
 * <p>
 * 配置键：{@code persistence.mode}（Config / CLI {@code --persistence}）。mix 模式下内存子引擎
 * 必须开启持久化，{@code NONE} 被 {@link MixStorageEngine} 拒绝。
 */
public enum PersistenceMode {

    NONE, SNAPSHOT, AOF, BOTH;

    /** 配置键（单一事实源）。 */
    public static final String KEY = "persistence.mode";

    /** 解析配置值（大小写不敏感，容忍首尾空白）；未知值抛 {@link IllegalArgumentException}。 */
    public static PersistenceMode fromName(String name) {
        if (name == null) {
            throw new IllegalArgumentException("persistence.mode must be non-null");
        }
        switch (name.trim().toLowerCase(Locale.ROOT)) {
            case "none":
                return NONE;
            case "snapshot":
                return SNAPSHOT;
            case "aof":
                return AOF;
            case "both":
                return BOTH;
            default:
                throw new IllegalArgumentException(
                        "unknown persistence.mode: '" + name + "' (expected none / snapshot / aof / both)");
        }
    }
}
