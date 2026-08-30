package com.github.obhen233.exec.view;

import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.exec.QueryResult;
import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.exec.cte.CteTable;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.SelectStmt;
import com.github.obhen233.sql.ast.StarExpr;
import com.github.obhen233.type.Schema;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 视图定义（P21）：{@code CREATE [MATERIALIZED] VIEW name AS SELECT ...}。
 * <p>
 * 普通视图在查询内联时重新执行定义 SELECT 并把结果物化为 CTE；物化视图在 CREATE/REFRESH
 * 时执行定义并把结果行集持久化（查询读存储行，不重执行）。可更新视图（单表列投影：
 * 每项为 {@code *} 或裸列引用，可有别名）支持 INSERT/UPDATE/DELETE 重写到底层表
 * （{@link #columnMapping}）。
 */
public final class View {

    private final String name;
    private final boolean materialized;
    private final SelectStmt select;
    private List<String> columnNames; // 物化视图结果列名；普通视图 null
    private List<String> typeNames;   // 物化视图结果列类型；普通视图 null
    private List<Object[]> rows;      // 物化视图存储行集；普通视图 null

    public View(String name, boolean materialized, SelectStmt select) {
        if (name == null || select == null) {
            throw new IllegalArgumentException("name/select must be non-null");
        }
        this.name = name.toLowerCase(Locale.ROOT);
        this.materialized = materialized;
        this.select = select;
    }

    public String name() {
        return name;
    }

    public boolean materialized() {
        return materialized;
    }

    public SelectStmt select() {
        return select;
    }

    /** 物化视图是否已持有存储行集（CREATE/REFRESH 后 true）。 */
    public boolean hasRows() {
        return rows != null;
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

    /** 记录物化结果（CREATE/REFRESH 执行定义 SELECT 后调用）。 */
    public void setResult(QueryResult result) {
        this.columnNames = new ArrayList<>(result.columns());
        this.typeNames = new ArrayList<>(result.types());
        this.rows = new ArrayList<>(result.rows().size());
        for (Object[] r : result.rows()) {
            this.rows.add(r.clone());
        }
    }

    /** 物化视图 → 可查询 CTE（存储行集）。 */
    public CteTable toCteTable() {
        if (!materialized || !hasRows()) {
            throw new IllegalStateException("view has no materialized rows: " + name);
        }
        return new CteTable(name, columnNames, typeNames, rows);
    }

    /** 底层表名（单表无 JOIN 的视图；否则 null）。 */
    public String baseTable() {
        if (select.tables().size() == 1 && select.joins().isEmpty()) {
            return select.tables().get(0).table();
        }
        return null;
    }

    /**
     * 视图列 → 底层表列映射（可更新视图）：每投影项须为 {@code *}（展开全部基表列）或
     * 裸列引用（可有别名，视图列名 = 别名/原列名）。列必须存在于基表。非可更新视图抛错。
     */
    public Map<String, String> columnMapping(StorageEngine engine) {
        String base = baseTable();
        if (base == null) {
            throw new SqlExecException("view " + name + " is not updatable: must reference a single table");
        }
        Schema s = engine.schema(base);
        if (s == null) {
            throw new SqlExecException(com.github.obhen233.type.errorcode.ErrorCode.TABLE_NOT_FOUND,
                    "no such table: " + base);
        }
        Map<String, String> mapping = new LinkedHashMap<>();
        for (SelectStmt.SelectItem item : select.items()) {
            Expression e = item.expr();
            if (e instanceof StarExpr) {
                StarExpr st = (StarExpr) e;
                if (st.qualifier() != null && !st.qualifier().equalsIgnoreCase(base)) {
                    throw new SqlExecException("view " + name + " is not updatable: star qualifier must be the base table");
                }
                for (Schema.Column c : s.columns()) {
                    mapping.put(c.name().toLowerCase(Locale.ROOT), c.name());
                }
            } else if (e instanceof ColumnRefExpr) {
                ColumnRefExpr ref = (ColumnRefExpr) e;
                if (ref.table() != null && !ref.table().equalsIgnoreCase(base)) {
                    throw new SqlExecException("view " + name + " is not updatable: column qualifier must be the base table");
                }
                if (s.indexOf(ref.column()) < 0) {
                    throw new SqlExecException("unknown column '" + ref.column() + "' in base table " + base);
                }
                String viewCol = item.alias() == null ? ref.column() : item.alias();
                mapping.put(viewCol.toLowerCase(Locale.ROOT), ref.column());
            } else {
                throw new SqlExecException("view " + name
                        + " is not updatable: projected expression must be a column reference");
            }
        }
        return mapping;
    }

    /** 是否为可更新视图（单表、无 DISTINCT/ORDER BY/分页、每投影项为列引用）。 */
    public boolean isUpdatable(StorageEngine engine) {
        if (materialized) {
            return false; // 物化视图不可更新（对齐 MySQL：物化/派生表只读）
        }
        if (select.distinct() || !select.joins().isEmpty()) {
            return false;
        }
        if (select.tables().size() != 1 || !select.orderBy().isEmpty() || select.size() != null) {
            return false;
        }
        try {
            columnMapping(engine); // 同时校验投影全为列引用（聚合/函数投影不可更新）
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 重建可再解析的 CREATE 语句文本（供 views.bin 持久化，重启后 Parser.parse 重建）。 */
    public String toCreateSql() {
        return "CREATE " + (materialized ? "MATERIALIZED " : "") + "VIEW " + name + " AS " + select;
    }

    @Override
    public String toString() {
        return toCreateSql();
    }
}
