package com.github.obhen233.type.errorcode;

import java.util.ArrayList;
import java.util.List;

/**
 * 错误码表工厂（P29）：把 {@link ErrorCode} 枚举即时生成为
 * {@code information_schema.error_codes} 视图的行（{@code code / sqlstate / description / category}），
 * 代码与表同源、无持久化文件、无 IO。
 */
public final class ErrorCodeTable {

    /** 表列名（固定顺序）。 */
    public static List<String> columns() {
        List<String> c = new ArrayList<>(4);
        c.add("code");
        c.add("sqlstate");
        c.add("description");
        c.add("category");
        return c;
    }

    /** 表列显示类型（BIGINT / VARCHAR）。 */
    public static List<String> columnTypes() {
        List<String> t = new ArrayList<>(4);
        t.add("BIGINT");
        t.add("VARCHAR");
        t.add("VARCHAR");
        t.add("VARCHAR");
        return t;
    }

    /** 全部错误码行（规范化值：Long/String）。 */
    public static List<Object[]> rows() {
        List<Object[]> rows = new ArrayList<>(ErrorCode.values().length);
        for (ErrorCode e : ErrorCode.values()) {
            rows.add(new Object[]{(long) e.code(), e.sqlstate(), e.description(), e.category()});
        }
        return rows;
    }
}
