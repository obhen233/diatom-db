package com.github.obhen233.exec;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 查询结果：列名 + 列类型（显示名）+ 行（每行 Object[] 规范化值）+ 影响行数/消息。
 * <p>
 * SELECT 返回列元数据与行数据（{@link #format()} 可渲染为对齐文本）；DML/DDL
 * 返回影响行数与消息（列为空）。
 */
public final class QueryResult {

    private final List<String> columns;
    private final List<String> types;
    private final List<Object[]> rows;
    private final long affectedRows;
    private final String message;

    private QueryResult(List<String> columns, List<String> types, List<Object[]> rows,
                        long affectedRows, String message) {
        this.columns = Collections.unmodifiableList(new ArrayList<>(columns));
        this.types = Collections.unmodifiableList(new ArrayList<>(types));
        this.rows = Collections.unmodifiableList(new ArrayList<>(rows));
        this.affectedRows = affectedRows;
        this.message = message;
    }

    /** DML/DDL 结果：仅影响行数 + 消息。 */
    public static QueryResult ok(long affectedRows, String message) {
        return new QueryResult(Collections.<String>emptyList(), Collections.<String>emptyList(),
                Collections.<Object[]>emptyList(), affectedRows, message);
    }

    /** SELECT 结果。 */
    public static QueryResult query(List<String> columns, List<String> types, List<Object[]> rows) {
        return new QueryResult(columns, types, rows, 0, null);
    }

    public List<String> columns() {
        return columns;
    }

    public List<String> types() {
        return types;
    }

    public List<Object[]> rows() {
        return rows;
    }

    public long affectedRows() {
        return affectedRows;
    }

    public String message() {
        return message;
    }

    public int rowCount() {
        return rows.size();
    }

    /** 第 row 行第 col 列的值（规范化值）。 */
    public Object value(int row, int col) {
        return rows.get(row)[col];
    }

    /** 渲染为对齐文本表（调试/CLI）。 */
    public String format() {
        StringBuilder sb = new StringBuilder();
        if (columns.isEmpty()) {
            sb.append(message == null ? "" : message);
            return sb.toString();
        }
        String[] headers = new String[columns.size()];
        for (int i = 0; i < columns.size(); i++) {
            String t = i < types.size() && types.get(i) != null && !types.get(i).isEmpty()
                    ? columns.get(i) + " " + types.get(i) : columns.get(i);
            headers[i] = t;
        }
        List<String[]> text = new ArrayList<>(rows.size());
        for (Object[] r : rows) {
            String[] line = new String[r.length];
            for (int i = 0; i < r.length; i++) {
                line[i] = Values.display(r[i]);
            }
            text.add(line);
        }
        int[] width = new int[headers.length];
        for (int i = 0; i < headers.length; i++) {
            width[i] = headers[i].length();
            for (String[] line : text) {
                if (i < line.length) {
                    width[i] = Math.max(width[i], line[i].length());
                }
            }
        }
        appendRow(sb, headers, width);
        sb.append('\n');
        for (String[] line : text) {
            appendRow(sb, line, width);
            sb.append('\n');
        }
        return sb.toString();
    }

    private static void appendRow(StringBuilder sb, String[] cells, int[] width) {
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) {
                sb.append(" | ");
            }
            sb.append(cells[i]);
            int pad = width[i] - cells[i].length();
            for (int k = 0; k < pad; k++) {
                sb.append(' ');
            }
        }
    }

    @Override
    public String toString() {
        return format();
    }
}
