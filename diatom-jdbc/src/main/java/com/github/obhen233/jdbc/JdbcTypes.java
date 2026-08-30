package com.github.obhen233.jdbc;

import java.sql.Types;
import java.util.Locale;

/** 引擎类型显示名 ↔ {@link java.sql.Types} 映射（P11 元数据）。 */
final class JdbcTypes {

    private JdbcTypes() {
    }

    /** 类型显示名（可能为 null/空）→ java.sql.Types；未知返回 OTHER。 */
    static int toSqlType(String typeName) {
        if (typeName == null || typeName.isEmpty()) {
            return Types.OTHER;
        }
        switch (typeName.toUpperCase(Locale.ROOT)) {
            case "INT":
                return Types.INTEGER;
            case "BIGINT":
                return Types.BIGINT;
            case "FLOAT":
                return Types.FLOAT;
            case "DOUBLE":
                return Types.DOUBLE;
            case "VARCHAR":
                return Types.VARCHAR;
            case "VARBINARY":
                return Types.VARBINARY;
            case "BOOLEAN":
                return Types.BOOLEAN;
            default:
                return Types.OTHER;
        }
    }

    /** 类型显示名 → 默认显示宽度/精度（元数据用）。 */
    static int displaySize(String typeName) {
        switch (toSqlType(typeName)) {
            case Types.BIGINT:
                return 19;
            case Types.INTEGER:
                return 10;
            case Types.FLOAT:
                return 24;
            case Types.DOUBLE:
                return 24;
            case Types.VARCHAR:
            case Types.VARBINARY:
                return 65535;
            case Types.BOOLEAN:
                return 5;
            default:
                return 24;
        }
    }
}
