package com.github.obhen233.sql.dialect;

import java.util.Locale;

/**
 * SQL 方言抽象层（P21）：{@code diatom}/{@code mysql}/{@code postgres}。
 * <p>
 * 仅做词法/语法微调（不做解析器重写）：postgres 支持 {@code ||} 字符串拼接、{@code ILIKE}
 * 大小写不敏感匹配、{@code expr::type} 强转与 {@code LIMIT n [OFFSET m]}；mysql 支持
 * {@code LIMIT m, n} / {@code LIMIT n OFFSET m}；diatom 为原生 {@code PAGE n SIZE m} 分页。
 * 会话级设置经 {@code SET DIALECT = name}（{@code com.github.obhen233.exec.SessionState}）。
 */
public enum Dialect {

    /** DiatomDB 原生方言（默认）：PAGE/SIZE 分页，无 ||/ILIKE/::。 */
    DIATOM,
    /** MySQL 兼容：LIMIT 分页。 */
    MYSQL,
    /** PostgreSQL 兼容：|| 拼接、ILIKE、:: 强转、LIMIT/OFFSET 分页。 */
    POSTGRES;

    /** 按名称解析（大小写不敏感；未知抛 IllegalArgumentException）。 */
    public static Dialect fromName(String name) {
        if (name == null) {
            throw new IllegalArgumentException("dialect must be specified");
        }
        return valueOf(name.toUpperCase(Locale.ROOT));
    }
}
