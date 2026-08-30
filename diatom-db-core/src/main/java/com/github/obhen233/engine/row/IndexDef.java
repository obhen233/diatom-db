package com.github.obhen233.engine.row;

/**
 * 二级索引定义（持久化到 catalog）：索引名 + 索引列名。
 * <p>
 * P6 仅支持**单列**索引（索引树 key = 编码后的列值 + 主键，order 无关，供等值点查/回表）。
 */
final class IndexDef {

    private final String name;
    private final String column;

    IndexDef(String name, String column) {
        this.name = name;
        this.column = column;
    }

    String name() {
        return name;
    }

    String column() {
        return column;
    }
}
