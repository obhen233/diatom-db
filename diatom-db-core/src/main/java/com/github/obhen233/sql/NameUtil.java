package com.github.obhen233.sql;

/**
 * 多库限定名工具（P28）：{@code db.table} / {@code db.table.col} 名称的拆解与拼接。
 * <p>
 * 约定：物理表名可携带 {@code db.} 前缀用于跨库路由；未限定名（无点）解析到当前库
 * （Executor 按会话当前库做限定）。列引用 {@code db.t.col} 的表段在前缀被剥离后用于
 * 与 TupleSchema 来源表别名匹配（别名一律为表名末段）。
 */
public final class NameUtil {

    private NameUtil() {
    }

    /** 是否带库前缀（含点）。 */
    public static boolean hasDb(String name) {
        return name != null && name.indexOf('.') >= 0;
    }

    /** 取库名（第一个点之前）；未限定名返回 null。 */
    public static String dbOf(String qualified) {
        int dot = qualified == null ? -1 : qualified.indexOf('.');
        return dot < 0 ? null : qualified.substring(0, dot);
    }

    /** 取本地表名（第一个点之后）；未限定名原样返回。 */
    public static String localName(String qualified) {
        int dot = qualified == null ? -1 : qualified.indexOf('.');
        return dot < 0 ? qualified : qualified.substring(dot + 1);
    }

    /** 拼限定名 {@code db + "." + local}；db 为 null/空时返回 local。 */
    public static String qualify(String db, String local) {
        if (db == null || db.isEmpty()) {
            return local;
        }
        return db + "." + local;
    }
}
