package com.github.obhen233.exec.cte;

import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 物化公共表表达式（CTE，SQL99 P31）：表名 + 列名 + 列类型名 + 行集。
 * <p>
 * 非递归 CTE 执行锚点后一次性物化；递归 CTE 中同一对象承载工作集（{@link #setRows} 每轮
 * 替换）与最终不动点行集。列类型名为执行期推导的结果类型（BIGINT/VARCHAR 等），
 * {@link #toSchema()} 供 Planner/执行器把 CTE 名解析为可查询 Schema。
 */
public final class CteTable {

    private final String name;
    private final List<String> columnNames;
    private final List<String> typeNames;
    private List<Object[]> rows; // 递归工作集可变

    public CteTable(String name, List<String> columnNames, List<String> typeNames,
                    List<Object[]> rows) {
        if (name == null || columnNames == null || columnNames.isEmpty()) {
            throw new IllegalArgumentException("CTE requires a name and columns");
        }
        this.name = name;
        this.columnNames = Collections.unmodifiableList(new ArrayList<>(columnNames));
        this.typeNames = typeNames == null ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(typeNames));
        this.rows = rows == null ? new ArrayList<Object[]>() : new ArrayList<>(rows);
    }

    public String name() {
        return name;
    }

    public List<String> columnNames() {
        return columnNames;
    }

    public List<String> typeNames() {
        return typeNames;
    }

    public List<Object[]> rows() {
        return rows;
    }

    /** 替换行集（递归工作集 / 收敛后全量）。 */
    public void setRows(List<Object[]> rows) {
        this.rows = rows == null ? new ArrayList<Object[]>() : new ArrayList<>(rows);
    }

    /** 构建可查询 Schema（无主键，默认 UTF-8/二进制，NULL 可空）。 */
    public Schema toSchema() {
        List<Schema.Column> cols = new ArrayList<>(columnNames.size());
        for (int i = 0; i < columnNames.size(); i++) {
            String typeName = i < typeNames.size() ? typeNames.get(i) : "";
            cols.add(new Schema.Column(columnNames.get(i), dataTypeOf(typeName)));
        }
        return new Schema(name, cols, -1);
    }

    /** 结果类型名 → DataType（未知/空 → VARCHAR 兜底，避免 Schema 列类型 null 断点）。 */
    private static DataType dataTypeOf(String typeName) {
        if (typeName == null) {
            return DataType.VARCHAR;
        }
        String t = typeName.toUpperCase();
        if (t.equals("BIGINT") || t.equals("INT")) {
            return DataType.BIGINT;
        }
        if (t.equals("DOUBLE") || t.equals("FLOAT")) {
            return DataType.DOUBLE;
        }
        if (t.equals("VARBINARY")) {
            return DataType.VARBINARY;
        }
        return DataType.VARCHAR;
    }
}
