package com.github.obhen233.config;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.EngineRegistry;
import com.github.obhen233.engine.MixStorageEngine;
import com.github.obhen233.engine.StorageEngine;

import java.io.IOException;
import java.util.Locale;

/**
 * 库模式 → 引擎创建（P24）：按 {@link DbMode}（{@code --db-mode} / 配置 {@code db.mode}）与
 * {@code --engine} 解析出最终引擎：
 * <ul>
 *   <li>MIX — 构建 {@link MixStorageEngine}，defaultEngine = {@code --engine}（须为四种子引擎之一）
 *       或配置 {@code db.mode.default.engine}（默认 row_mem）；</li>
 *   <li>ROW — 仅允许 row_* 引擎（默认 row_mem）；</li>
 *   <li>COLUMN — 仅允许 col_* 引擎（默认 col_mem）；</li>
 *   <li>null（未指定模式）— 沿用 {@code --engine}（现状，默认 row_mvcc）。</li>
 * </ul>
 */
public final class DbManager {

    private DbManager() {
    }

    /** 按模式 + 引擎名创建并 open 引擎；mode 为 null 时沿用引擎名（历史行为）。 */
    public static StorageEngine create(DbMode mode, String engineName, EngineContext ctx) throws IOException {
        if (mode == DbMode.MIX) {
            String def = engineName != null ? engineName
                    : ctx.config().getString(MixStorageEngine.KEY_DEFAULT_ENGINE, "row_mem");
            return MixStorageEngine.create(def, ctx);
        }
        if (mode == DbMode.ROW) {
            String eng = engineName != null ? engineName : "row_mem";
            ensurePrefix(eng, "row_", "row");
            return EngineRegistry.create(eng, ctx);
        }
        if (mode == DbMode.COLUMN) {
            String eng = engineName != null ? engineName : "col_mem";
            ensurePrefix(eng, "col_", "column");
            return EngineRegistry.create(eng, ctx);
        }
        String eng = engineName != null ? engineName
                : ctx.config().getString("engine", "row_mvcc");
        return EngineRegistry.create(eng, ctx);
    }

    private static void ensurePrefix(String engineName, String prefix, String modeLabel) {
        String n = engineName.toLowerCase(Locale.ROOT);
        if (!n.startsWith(prefix)) {
            throw new IllegalArgumentException(
                    modeLabel + " mode requires a " + prefix + "* engine, got: " + engineName);
        }
    }
}
