package com.github.obhen233.web;

import com.github.obhen233.engine.MultiDbEngine;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.type.Schema;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P12 Web SQL 工具：Schema 控制器（GET /api/schema）。
 * <p>
 * 返回全部表：表名 + 列定义（名/类型/可空/主键/字符集/排序规则）+ 行数 + 引擎名。
 * <p>
 * P34 多库支持：构造传入 Executor 包装后的引擎（可能为 {@link MultiDbEngine}），
 * {@code tables(db)} 按库路由到对应子引擎——修「只显示根库表」bug；{@code databases()}
 * 返回全部已建库名。
 */
public final class SchemaController {

    private final StorageEngine engine;

    /** 传入 Executor 包装后的引擎（可能为 MultiDbEngine 路由引擎）。 */
    public SchemaController(StorageEngine engine) {
        this.engine = engine;
    }

    /** 表清单（根库表）→ JSON 友好的 List&lt;Map&gt;。 */
    public List<Map<String, Object>> tables() {
        return tables(null);
    }

    /** 按库取表清单；db 空/null = 引擎本身（根库）。 */
    public List<Map<String, Object>> tables(String db) {
        StorageEngine e = engineFor(db);
        List<Map<String, Object>> out = new ArrayList<>();
        for (String table : e.tableNames()) {
            Schema schema = e.schema(table);
            if (schema == null) {
                continue;
            }
            out.add(tableInfo(e, table, schema));
        }
        return out;
    }

    private Map<String, Object> tableInfo(StorageEngine e, String table, Schema schema) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("name", schema.tableName());
        t.put("engine", e.engineName());
        List<Map<String, Object>> cols = new ArrayList<>();
        for (int i = 0; i < schema.columnCount(); i++) {
            Schema.Column c = schema.column(i);
            Map<String, Object> col = new LinkedHashMap<>();
            col.put("name", c.name());
            col.put("type", c.type().name());
            col.put("nullable", c.nullable());
            col.put("primaryKey", i == schema.primaryKeyIndex());
            col.put("charset", c.charset().name());
            col.put("collation", c.collation().name());
            cols.add(col);
        }
        t.put("columns", cols);
        t.put("rowCount", e.rowCount(table));
        return t;
    }

    /** 已建库清单（P28 多库）；非多库引擎返回空列表。 */
    public List<String> databases() {
        if (engine instanceof MultiDbEngine) {
            return new ArrayList<>(((MultiDbEngine) engine).catalog().names());
        }
        return new ArrayList<>();
    }

    /** 目标库引擎；db 空/null = 根库引擎（多库下取 {@code MultiDbEngine.rootEngine()}，非聚合包装）。 */
    private StorageEngine engineFor(String db) {
        if (db == null || db.isEmpty()) {
            if (engine instanceof MultiDbEngine) {
                return ((MultiDbEngine) engine).rootEngine();
            }
            return engine;
        }
        if (engine instanceof MultiDbEngine) {
            return ((MultiDbEngine) engine).engineFor(db);
        }
        return engine;
    }
}
