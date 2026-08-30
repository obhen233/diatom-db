package com.github.obhen233.config;

import java.util.Locale;

/**
 * 库模式（P24 混合模式）：决定一个数据库允许哪些引擎建表。
 * <ul>
 *   <li>{@link #ROW} — 仅行式引擎（row_*）；</li>
 *   <li>{@link #COLUMN} — 仅列式引擎（col_*）；</li>
 *   <li>{@link #MIX} — 行式 + 列式共存，{@code CREATE TABLE ... ENGINE=} 四选一。</li>
 * </ul>
 * 启动参数（{@code --db-mode} / 配置文件 {@code db.mode}）与建库参数指定。
 */
public enum DbMode {

    ROW, COLUMN, MIX;

    /** 解析大小写不敏感模式名："row"→ROW、"col"/"column"→COLUMN、"mix"→MIX；其它抛 {@link IllegalArgumentException}。 */
    public static DbMode fromName(String name) {
        if (name == null) {
            throw new IllegalArgumentException("db mode must be non-null");
        }
        switch (name.trim().toLowerCase(Locale.ROOT)) {
            case "row":
                return ROW;
            case "col":
            case "column":
                return COLUMN;
            case "mix":
                return MIX;
            default:
                throw new IllegalArgumentException(
                        "unknown db mode: '" + name + "' (expected row / column / mix)");
        }
    }
}
