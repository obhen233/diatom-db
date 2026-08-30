package com.github.obhen233.infoschema;

import com.github.obhen233.auth.AccessController;
import com.github.obhen233.auth.system.Mask;
import com.github.obhen233.auth.system.Privilege;
import com.github.obhen233.auth.system.RlsPolicy;
import com.github.obhen233.auth.system.Role;
import com.github.obhen233.auth.system.User;
import com.github.obhen233.auth.UserManager;
import com.github.obhen233.catalog.Database;
import com.github.obhen233.catalog.DatabaseCatalog;
import com.github.obhen233.common.Config;
import com.github.obhen233.common.Version;
import com.github.obhen233.engine.EngineRegistry;
import com.github.obhen233.engine.MultiDbEngine;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.exec.event.EventScheduler;
import com.github.obhen233.exec.proc.ProcedureManager;
import com.github.obhen233.exec.sequence.Sequence;
import com.github.obhen233.exec.sequence.SequenceManager;
import com.github.obhen233.exec.trigger.TriggerManager;
import com.github.obhen233.exec.view.View;
import com.github.obhen233.exec.view.ViewManager;
import com.github.obhen233.sql.NameUtil;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import com.github.obhen233.type.constraint.ForeignKeyDef;
import com.github.obhen233.type.constraint.PartitionDef;
import com.github.obhen233.type.constraint.UniqueConstraint;
import com.github.obhen233.type.errorcode.ErrorCode;
import com.github.obhen233.type.errorcode.ErrorCodeTable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * 内建系统库 information_schema（P28）：把对象域（库/表/列/引擎/序列/事件/分区/索引/约束）、
 * 认证域（用户/主机）、授权域（角色/授权/权限/RLS/掩码）、系统配置域（系统配置/服务设置/网络权限）、
 * 错误码域与版本全部做成**只读虚拟表**（无物化存储，每次查询即时生成行）。
 * <p>
 * Executor 构造时注册本实例并注入 Planner 与扫描算子：{@code SELECT * FROM information_schema.tables}
 * 走既有 Volcano 管线（WHERE/ORDER BY/JOIN 均可用），数据源与各 {@code *.bin} 权威文件及
 * {@link Config} 同源，不额外维护一套配置。
 */
public final class InfoSchema {

    /** 系统库名（大小写不敏感；USE information_schema 亦可用）。 */
    public static final String DB = "information_schema";

    /** 虚拟表：schema + 行生成器。 */
    private static final class VirtualTable {
        final Schema schema;
        final Supplier<List<Object[]>> rows;

        VirtualTable(Schema schema, Supplier<List<Object[]>> rows) {
            this.schema = schema;
            this.rows = rows;
        }
    }

    private final StorageEngine engine;
    private final Config config;
    private final AccessController accessController;
    private final SequenceManager sequenceManager;
    private final EventScheduler eventScheduler;
    private final ViewManager viewManager;
    private final TriggerManager triggerManager;
    private final ProcedureManager procedureManager;

    private final Map<String, VirtualTable> tables = new LinkedHashMap<>();

    public InfoSchema(StorageEngine engine, Config config, AccessController accessController,
                      SequenceManager sequenceManager, EventScheduler eventScheduler,
                      ViewManager viewManager, TriggerManager triggerManager,
                      ProcedureManager procedureManager) {
        if (engine == null) {
            throw new IllegalArgumentException("engine must be non-null");
        }
        this.engine = engine;
        this.config = config;
        this.accessController = accessController;
        this.sequenceManager = sequenceManager;
        this.eventScheduler = eventScheduler;
        this.viewManager = viewManager;
        this.triggerManager = triggerManager;
        this.procedureManager = procedureManager;
        register();
    }

    // ==================== 对外 API ====================

    /** 全部虚拟表名（小写；含别名）。 */
    public Set<String> tableNames() {
        return Collections.unmodifiableSet(new TreeSet<>(tables.keySet()));
    }

    /** 表是否存在于信息模式（忽略大小写）。 */
    public boolean exists(String local) {
        return tables.containsKey(local.toLowerCase(Locale.ROOT));
    }

    /** 虚拟表 schema；不存在抛 {@link ErrorCode#TABLE_NOT_FOUND}。 */
    public Schema schema(String local) {
        VirtualTable vt = require(local);
        return vt.schema;
    }

    /** 虚拟表行（规范化值：Long/String/Boolean 等）；不存在抛 {@link ErrorCode#TABLE_NOT_FOUND}。 */
    public List<Object[]> rows(String local) {
        VirtualTable vt = require(local);
        return vt.rows.get();
    }

    /** 虚拟表行数估计（优化器代价用；行生成廉价，直接取当前行数）。 */
    public long estimateRows(String local) {
        return rows(local).size();
    }

    private VirtualTable require(String local) {
        VirtualTable vt = tables.get(local == null ? null : local.toLowerCase(Locale.ROOT));
        if (vt == null) {
            throw new SqlExecException(ErrorCode.TABLE_NOT_FOUND, "no such table: " + DB + "." + local);
        }
        return vt;
    }

    // ==================== 注册 ====================

    private void register() {
        // ---- 对象域 ----
        table("databases", cols(col("schema_name")), this::databasesRows);
        table("schemata", cols(col("schema_name")), this::databasesRows); // DATABASE 别名
        table("tables", cols(col("table_schema"), col("table_name"), col("engine"),
                        col("table_type"), col("persistence"), col("row_count", DataType.BIGINT)),
                this::tablesRows);
        table("columns", cols(col("table_schema"), col("table_name"), col("column_name"),
                        col("data_type"), col("character_maximum_length", DataType.BIGINT),
                        col("nullable"), col("charset"), col("collation"),
                        col("column_key"), col("mask")),
                this::columnsRows);
        table("engines", cols(col("engine"), col("support"), col("comment"), col("transactions"),
                        col("features")),
                this::enginesRows);
        table("sequences", cols(col("sequence_name"), col("start_value", DataType.BIGINT),
                        col("increment", DataType.BIGINT), col("min_value", DataType.BIGINT),
                        col("max_value", DataType.BIGINT), col("cycle"), col("current_value", DataType.BIGINT),
                        col("is_auto_increment"), col("auto_column")),
                this::sequencesRows);
        table("events", cols(col("event_name"), col("enabled"), col("every", DataType.BIGINT),
                        col("unit"), col("body")),
                this::eventsRows);
        table("partitions", cols(col("table_schema"), col("table_name"), col("partition_type"),
                        col("partition_column"), col("partition_count", DataType.BIGINT)),
                this::partitionsRows);
        table("indexes", cols(col("table_schema"), col("table_name"), col("index_name"),
                        col("column_name"), col("is_unique"), col("index_type")),
                this::indexesRows);
        table("statistics", cols(col("table_schema"), col("table_name"), col("index_name"),
                        col("column_name"), col("is_unique"), col("index_type")),
                this::indexesRows); // MySQL 别名
        table("table_constraints", cols(col("table_schema"), col("table_name"), col("constraint_name"),
                        col("constraint_type"), col("constraint_columns")),
                this::constraintsRows);
        table("views", cols(col("view_name"), col("view_sql")), this::viewsRows);
        table("triggers", cols(col("trigger_name"), col("event_object_table"),
                        col("action_timing"), col("event_manipulation"), col("action_statement")),
                this::triggersRows);
        // ---- 认证域 ----
        table("users", cols(col("user_name"), col("host"), col("password_hash"), col("status"),
                        col("roles")),
                this::usersRows);
        table("user_hosts", cols(col("user_name"), col("host")), this::userHostsRows);
        // ---- 授权域 ----
        table("roles", cols(col("role_name"), col("privilege_count", DataType.BIGINT)), this::rolesRows);
        table("role_grants", cols(col("user_name"), col("role_name")), this::roleGrantsRows);
        table("privileges", cols(col("role_name"), col("action"), col("scope"), col("object"), col("column")),
                this::privilegesRows);
        table("rls_policies", cols(col("table_name"), col("predicate"), col("roles")), this::rlsRows);
        table("masks", cols(col("table_name"), col("column_name"), col("mask_type")), this::masksRows);
        // ---- 系统配置 / 网络域 ----
        table("system_config", cols(col("variable_name"), col("value")), this::systemConfigRows);
        table("global_variables", cols(col("variable_name"), col("value")), this::systemConfigRows); // 别名
        table("server_settings", cols(col("name"), col("value")), this::serverSettingsRows);
        table("network_permissions", cols(col("user_name"), col("host")), this::userHostsRows);
        // ---- 错误码 / 版本 ----
        table("error_codes", cols(col("code", DataType.BIGINT), col("sqlstate"), col("description"),
                        col("category")),
                ErrorCodeTable::rows);
        table("version", cols(col("version")), this::versionRows);
    }

    private void table(String name, List<Schema.Column> columns, Supplier<List<Object[]>> rows) {
        // 虚拟表 Schema：主键无，全列可空，VARCHAR 默认 UTF-8 二进制排序规则
        tables.put(name, new VirtualTable(new Schema(DB, columns, -1), rows));
    }

    private static Schema.Column col(String name) {
        return new Schema.Column(name, DataType.VARCHAR);
    }

    private static Schema.Column col(String name, DataType type) {
        return new Schema.Column(name, type);
    }

    private static List<Schema.Column> cols(Schema.Column... cs) {
        List<Schema.Column> out = new ArrayList<>(cs.length);
        Collections.addAll(out, cs);
        return out;
    }

    // ==================== 行生成（与权威文件/Config 同源） ====================

    private List<Object[]> databasesRows() {
        List<Object[]> rows = new ArrayList<>();
        for (String name : databaseNames()) {
            rows.add(new Object[]{name});
        }
        return rows;
    }

    private List<String> databaseNames() {
        List<String> names = new ArrayList<>();
        if (engine instanceof MultiDbEngine) {
            names.addAll(((MultiDbEngine) engine).catalog().names());
        }
        names.add(DB);
        return names;
    }

    /** 枚举全部真实表（根库裸名 + 已打开命名库 {@code db.local} 限定名）。 */
    private List<String> realTableNames() {
        List<String> names = new ArrayList<>(engine.tableNames());
        Collections.sort(names);
        return names;
    }

    private List<Object[]> tablesRows() {
        List<Object[]> rows = new ArrayList<>();
        for (String t : realTableNames()) {
            Schema s = engine.schema(t);
            if (s == null) {
                continue;
            }
            String db = NameUtil.dbOf(t);
            String local = NameUtil.localName(t);
            String engineName = engineFor(db).engineName();
            long count = engine.rowCount(t);
            rows.add(new Object[]{db == null ? "" : db, local, engineName, "BASE TABLE",
                    persistenceMode(), count});
        }
        return rows;
    }

    private List<Object[]> columnsRows() {
        List<Object[]> rows = new ArrayList<>();
        UserManager users = accessController.users();
        for (String t : realTableNames()) {
            Schema s = engine.schema(t);
            if (s == null) {
                continue;
            }
            String db = NameUtil.dbOf(t);
            String local = NameUtil.localName(t);
            for (int i = 0; i < s.columnCount(); i++) {
                Schema.Column c = s.column(i);
                Mask mask = users.maskFor(t, c.name());
                String key = i == s.primaryKeyIndex() ? "PRI" : "";
                rows.add(new Object[]{db == null ? "" : db, local, c.name(), c.type().name(),
                        c.length() == null ? null : (long) c.length(), // B10 声明长度
                        c.nullable() ? "YES" : "NO", c.charset().name(), c.collation().name(),
                        key, mask == null ? "" : mask.type().name()});
            }
        }
        return rows;
    }

    private List<Object[]> enginesRows() {
        // P33：SPI 全部引擎 + 能力矩阵（engine, support, comment, transactions, features）
        List<Object[]> rows = new ArrayList<>();
        Set<String> names = EngineRegistry.engineNames();
        List<String> sorted = new ArrayList<>(names);
        Collections.sort(sorted);
        for (String n : sorted) {
            com.github.obhen233.engine.spi.EngineProvider p = EngineRegistry.provider(n);
            com.github.obhen233.engine.spi.EngineCapability cap = p.capability();
            rows.add(new Object[]{n, "YES", p.comment(),
                    cap.supports(com.github.obhen233.engine.spi.EngineCapability.Capability.TRANSACTIONS)
                            ? "YES" : "NO",
                    cap.features()});
        }
        return rows;
    }

    private List<Object[]> sequencesRows() {
        List<Object[]> rows = new ArrayList<>();
        for (Sequence s : sequenceManager.all()) {
            rows.add(new Object[]{s.name(), s.start(), s.increment(), s.minValue(), s.maxValue(),
                    s.cycle() ? "Y" : "N", s.peekCurrent(), s.implicit() ? "Y" : "N",
                    s.column() == null ? "" : s.column()});
        }
        return rows;
    }

    private List<Object[]> eventsRows() {
        List<Object[]> rows = new ArrayList<>();
        for (com.github.obhen233.sql.ast.EventStmt e : eventScheduler.definitions()) {
            rows.add(new Object[]{e.name(), e.enabled() ? "Y" : "N", (long) e.every(),
                    e.unit().name(), e.body()});
        }
        return rows;
    }

    private List<Object[]> partitionsRows() {
        List<Object[]> rows = new ArrayList<>();
        for (String t : realTableNames()) {
            Schema s = engine.schema(t);
            if (s == null || s.partition() == null) {
                continue;
            }
            PartitionDef p = s.partition();
            String db = NameUtil.dbOf(t);
            rows.add(new Object[]{db == null ? "" : db, NameUtil.localName(t), p.type().name(),
                    p.column(), (long) p.count()});
        }
        return rows;
    }

    private List<Object[]> indexesRows() {
        List<Object[]> rows = new ArrayList<>();
        for (String t : realTableNames()) {
            Schema s = engine.schema(t);
            if (s == null) {
                continue;
            }
            String db = NameUtil.dbOf(t);
            String local = NameUtil.localName(t);
            if (s.hasPrimaryKey()) {
                Schema.Column pk = s.column(s.primaryKeyIndex());
                rows.add(new Object[]{db == null ? "" : db, local, "PRIMARY", pk.name(), "Y", "BTREE"});
            }
        }
        return rows;
    }

    private List<Object[]> constraintsRows() {
        List<Object[]> rows = new ArrayList<>();
        for (String t : realTableNames()) {
            Schema s = engine.schema(t);
            if (s == null) {
                continue;
            }
            String db = NameUtil.dbOf(t);
            String local = NameUtil.localName(t);
            int n = 1;
            if (s.uniques() != null) {
                for (UniqueConstraint u : s.uniques()) {
                    rows.add(new Object[]{db == null ? "" : db, local,
                            "uq_" + local + "_" + n, "UNIQUE", String.join(",", u.columns())});
                    n++;
                }
            }
            if (s.foreignKeys() != null) {
                for (ForeignKeyDef f : s.foreignKeys()) {
                    rows.add(new Object[]{db == null ? "" : db, local,
                            "fk_" + local + "_" + n, "FOREIGN KEY",
                            String.join(",", f.childColumns()) + " REFERENCES " + f.refTable()});
                    n++;
                }
            }
        }
        return rows;
    }

    private List<Object[]> viewsRows() {
        List<Object[]> rows = new ArrayList<>();
        if (viewManager == null) {
            return rows;
        }
        for (String name : viewManager.names()) {
            View v = viewManager.lookup(name);
            if (v != null) {
                rows.add(new Object[]{v.name(), v.select().toString()});
            }
        }
        return rows;
    }

    private List<Object[]> triggersRows() {
        List<Object[]> rows = new ArrayList<>();
        if (triggerManager == null) {
            return rows;
        }
        for (com.github.obhen233.exec.trigger.Trigger t : triggerManager.definitions()) {
            rows.add(new Object[]{t.name(), t.table(), t.timing().name(),
                    t.event().name(), t.body().toString()});
        }
        return rows;
    }

    private List<Object[]> usersRows() {
        List<Object[]> rows = new ArrayList<>();
        UserManager users = accessController.users();
        for (User u : users.allUsers()) {
            rows.add(new Object[]{u.name(), u.host(), u.passwordHash(),
                    u.active() ? "Y" : "N", joinRoles(u.roles())});
        }
        return rows;
    }

    private List<Object[]> userHostsRows() {
        List<Object[]> rows = new ArrayList<>();
        UserManager users = accessController.users();
        for (User u : users.allUsers()) {
            rows.add(new Object[]{u.name(), u.host()});
        }
        return rows;
    }

    private List<Object[]> rolesRows() {
        List<Object[]> rows = new ArrayList<>();
        UserManager users = accessController.users();
        for (Role r : users.allRoles()) {
            rows.add(new Object[]{r.name(), (long) r.privileges().size()});
        }
        return rows;
    }

    private List<Object[]> roleGrantsRows() {
        List<Object[]> rows = new ArrayList<>();
        UserManager users = accessController.users();
        for (User u : users.allUsers()) {
            for (String rn : u.roles()) {
                rows.add(new Object[]{u.name(), rn});
            }
        }
        return rows;
    }

    private List<Object[]> privilegesRows() {
        List<Object[]> rows = new ArrayList<>();
        UserManager users = accessController.users();
        for (Role r : users.allRoles()) {
            for (Privilege p : r.privileges()) {
                rows.add(new Object[]{r.name(), p.action().name(), p.scope().name(),
                        objectName(p), p.column()});
            }
        }
        return rows;
    }

    private List<Object[]> rlsRows() {
        List<Object[]> rows = new ArrayList<>();
        UserManager users = accessController.users();
        for (RlsPolicy p : users.allPolicies()) {
            rows.add(new Object[]{p.table(), p.predicate(), joinRoles(p.roles())});
        }
        return rows;
    }

    private List<Object[]> masksRows() {
        List<Object[]> rows = new ArrayList<>();
        UserManager users = accessController.users();
        for (Mask m : users.allMasks()) {
            rows.add(new Object[]{m.table(), m.column(), m.type().name()});
        }
        return rows;
    }

    private List<Object[]> systemConfigRows() {
        List<Object[]> rows = new ArrayList<>();
        Map<String, String> vars = config == null
                ? Collections.<String, String>emptyMap() : config.asMap();
        for (Map.Entry<String, String> e : vars.entrySet()) {
            rows.add(new Object[]{e.getKey(), e.getValue()});
        }
        return rows;
    }

    private List<Object[]> serverSettingsRows() {
        List<Object[]> rows = new ArrayList<>();
        StorageEngine root = rootEngine();
        rows.add(new Object[]{"version", Version.VERSION});
        rows.add(new Object[]{"engine", root.engineName()});
        if (root.dataDirectory() != null) {
            rows.add(new Object[]{"data_directory", root.dataDirectory().toString()});
        }
        if (engine instanceof MultiDbEngine) {
            DatabaseCatalog catalog = ((MultiDbEngine) engine).catalog();
            for (String name : catalog.names()) {
                Database d = catalog.get(name);
                rows.add(new Object[]{"database." + name + ".mode",
                        d.mode() == null ? "" : d.mode().name().toLowerCase(Locale.ROOT)});
                if (d.defaultEngine() != null) {
                    rows.add(new Object[]{"database." + name + ".engine", d.defaultEngine()});
                }
            }
        }
        return rows;
    }

    private List<Object[]> versionRows() {
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[]{Version.VERSION});
        return rows;
    }

    // ==================== 工具 ====================

    /** 根引擎（解包路由协调器）。 */
    private StorageEngine rootEngine() {
        return engine instanceof MultiDbEngine ? ((MultiDbEngine) engine).rootEngine() : engine;
    }

    /** 目标库引擎；null 库名 = 根引擎。 */
    private StorageEngine engineFor(String db) {
        if (db == null || db.isEmpty()) {
            return rootEngine();
        }
        return engine instanceof MultiDbEngine ? ((MultiDbEngine) engine).engineFor(db) : engine;
    }

    /** 持久化模式（tables 视图列；配置缺失默认 both）。 */
    private String persistenceMode() {
        return config == null ? "both" : config.getString("persistence.mode", "both");
    }

    private static String objectName(Privilege p) {
        switch (p.scope()) {
            case GLOBAL:
                return "*";
            case TABLE:
                return p.table();
            case COLUMN:
                return p.table();
            default:
                return "";
        }
    }

    private static String joinRoles(Set<String> roles) {
        List<String> sorted = new ArrayList<>(roles);
        Collections.sort(sorted);
        return String.join(",", sorted);
    }
}
