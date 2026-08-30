package com.github.obhen233.jdbc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * JDBC 内部结果载体（P11）：embedded/remote 双后端的统一返回值。
 * <p>
 * 刻意不引用 diatom-db-core 的类型（QueryResult/ResultPacket 转换在各自后端完成）——
 * 使 thin 远程 jar 在只加载 {@link RemoteBackend} 时无需引擎/协议结果类。
 * <p>
 * 字段：{@code isQuery=true} 时列元数据 + 行数据；否则受影响行数 + 消息。
 */
final class JdbcResult {

    final List<String> columns;
    final List<String> types;
    final List<Object[]> rows;
    final long affectedRows;
    final String message;
    final boolean isQuery;

    JdbcResult(List<String> columns, List<String> types, List<Object[]> rows,
               long affectedRows, String message) {
        this.columns = columns == null ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(columns));
        this.types = types == null ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(types));
        this.rows = rows == null ? Collections.<Object[]>emptyList() : rows;
        this.affectedRows = affectedRows;
        this.message = message;
        this.isQuery = !this.columns.isEmpty();
    }

    /** SELECT 结果。 */
    static JdbcResult query(List<String> columns, List<String> types, List<Object[]> rows) {
        return new JdbcResult(columns, types, rows, 0, null);
    }

    /** DML/DDL 结果。 */
    static JdbcResult ok(long affectedRows, String message) {
        return new JdbcResult(Collections.<String>emptyList(), Collections.<String>emptyList(),
                Collections.<Object[]>emptyList(), affectedRows, message);
    }
}
