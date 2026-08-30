package com.github.obhen233.exec;

import com.github.obhen233.auth.AccessController;
import com.github.obhen233.auth.AuthStore;
import com.github.obhen233.auth.Authenticator;
import com.github.obhen233.auth.UserManager;
import com.github.obhen233.auth.system.Mask;
import com.github.obhen233.auth.system.Privilege;
import com.github.obhen233.auth.system.Role;
import com.github.obhen233.auth.system.User;
import com.github.obhen233.backup.BinlogManager;
import com.github.obhen233.backup.BinlogPurger;
import com.github.obhen233.backup.Flashback;
import com.github.obhen233.backup.FullBackup;
import com.github.obhen233.backup.IncrementalBackup;
import com.github.obhen233.backup.Restore;
import com.github.obhen233.catalog.DatabaseCatalog;
import com.github.obhen233.common.Config;
import com.github.obhen233.config.DbMode;
import com.github.obhen233.engine.AlterOp;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.EngineRegistry;
import com.github.obhen233.engine.MixStorageEngine;
import com.github.obhen233.engine.MultiDbEngine;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.SequenceStore;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.TransactionalEngine;
import com.github.obhen233.engine.spi.EngineCapability;
import com.github.obhen233.engine.spi.EngineProvider;
import com.github.obhen233.exec.cte.CteTable;
import com.github.obhen233.exec.cte.RecursiveCteOp;
import com.github.obhen233.exec.cte.SelectExecutor;
import com.github.obhen233.exec.proc.Procedure;
import com.github.obhen233.exec.proc.ProcedureManager;
import com.github.obhen233.exec.proc.ProcExecutor;
import com.github.obhen233.exec.proc.SignalException;
import com.github.obhen233.exec.view.View;
import com.github.obhen233.exec.view.ViewManager;
import com.github.obhen233.exec.trigger.Trigger;
import com.github.obhen233.exec.trigger.TriggerManager;
import com.github.obhen233.exec.operator.AggregateOp;
import com.github.obhen233.exec.operator.CteScanOp;
import com.github.obhen233.exec.operator.FilterOp;
import com.github.obhen233.exec.operator.HashJoinOp;
import com.github.obhen233.exec.operator.IndexNestedLoopJoinOp;
import com.github.obhen233.exec.operator.InfoSchemaScanOp;
import com.github.obhen233.exec.operator.NestedLoopJoinOp;
import com.github.obhen233.exec.operator.Operator;
import com.github.obhen233.exec.operator.OrderByOp;
import com.github.obhen233.exec.operator.ProjectOp;
import com.github.obhen233.exec.event.EventScheduler;
import com.github.obhen233.exec.operator.ScanOp;
import com.github.obhen233.exec.operator.SingleRowOp;
import com.github.obhen233.exec.operator.WindowOp;
import com.github.obhen233.exec.window.WindowFunctions;
import com.github.obhen233.exec.window.WindowPlan;
import com.github.obhen233.exec.sequence.SequenceManager;
import com.github.obhen233.infoschema.InfoSchema;
import com.github.obhen233.sql.NameUtil;
import com.github.obhen233.sql.Parser;
import com.github.obhen233.sql.TokenType;
import com.github.obhen233.sql.ast.AccountStmt;
import com.github.obhen233.sql.ast.DatabaseStmt;
import com.github.obhen233.sql.ast.ShowStmt;
import com.github.obhen233.sql.ast.UseStmt;
import com.github.obhen233.sql.ast.AlterTableStmt;
import com.github.obhen233.sql.ast.BackupStmt;
import com.github.obhen233.sql.ast.BetweenExpr;
import com.github.obhen233.sql.ast.BinaryExpr;
import com.github.obhen233.sql.ast.CallStmt;
import com.github.obhen233.sql.ast.CaseExpr;
import com.github.obhen233.sql.ast.CastExpr;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.ExistsExpr;
import com.github.obhen233.sql.ast.InExpr;
import com.github.obhen233.sql.ast.IsExpr;
import com.github.obhen233.sql.ast.GrantStmt;
import com.github.obhen233.sql.ast.LoginStmt;
import com.github.obhen233.sql.ast.LogoutStmt;
import com.github.obhen233.sql.ast.MaskStmt;
import com.github.obhen233.sql.ast.PolicyStmt;
import com.github.obhen233.sql.ast.ProcedureStmt;
import com.github.obhen233.sql.ast.ConvertExpr;
import com.github.obhen233.sql.ast.CreateIndexStmt;
import com.github.obhen233.sql.ast.CreateTableStmt;
import com.github.obhen233.sql.ast.DeleteStmt;
import com.github.obhen233.sql.ast.DropIndexStmt;
import com.github.obhen233.sql.ast.DropTableStmt;
import com.github.obhen233.sql.ast.EventStmt;
import com.github.obhen233.sql.ast.ExplainStmt;
import com.github.obhen233.sql.ast.SetDialectStmt;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.FlashbackStmt;
import com.github.obhen233.sql.ast.FuncCallExpr;
import com.github.obhen233.sql.ast.InsertStmt;
import com.github.obhen233.sql.ast.LikeExpr;
import com.github.obhen233.sql.ast.LiteralExpr;
import com.github.obhen233.sql.ast.PurgeBinlogStmt;
import com.github.obhen233.sql.ast.RenameTableStmt;
import com.github.obhen233.sql.ast.RestoreStmt;
import com.github.obhen233.sql.ast.SelectStmt;
import com.github.obhen233.sql.ast.SequenceStmt;
import com.github.obhen233.sql.ast.StarExpr;
import com.github.obhen233.sql.ast.Statement;
import com.github.obhen233.sql.ast.TransactionStmt;
import com.github.obhen233.sql.ast.TriggerStmt;
import com.github.obhen233.sql.ast.TruncateStmt;
import com.github.obhen233.sql.ast.UnaryExpr;
import com.github.obhen233.sql.ast.UnionStmt;
import com.github.obhen233.sql.ast.UpdateStmt;
import com.github.obhen233.sql.ast.ViewStmt;
import com.github.obhen233.sql.ast.WithStmt;
import com.github.obhen233.sql.ast.WindowCallExpr;
import com.github.obhen233.shard.ShardedEngine;
import com.github.obhen233.sql.opt.PlanNode;
import com.github.obhen233.sql.opt.PlanPrinter;
import com.github.obhen233.sql.opt.Planner;
import com.github.obhen233.sql.opt.Rule;
import com.github.obhen233.txn.CommitConflictException;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.errorcode.ErrorCode;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import com.github.obhen233.type.collation.Collation;
import com.github.obhen233.type.collation.CollationRegistry;
import com.github.obhen233.type.collation.Collations;
import com.github.obhen233.type.constraint.UniqueConstraint;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * SQL 执行器（P8）：AST → 算子管线 → {@link QueryResult}。
 * <p>
 * SELECT：星号展开 → 来源算子（单表顺序扫描 / 主键点查 / Nested Loop Join / Hash Join）
 * → WHERE 过滤 → 聚合（COUNT/SUM/AVG/MIN/MAX，无 GROUP BY）或 ORDER BY → 投影 →
 * DISTINCT → PAGE/SIZE 分页（含负数页码）。点查优化仅限 {@code WHERE pk = 常量}。
 * <p>
 * DML/DDL：INSERT（列映射 + NOT NULL + 主键编码）、UPDATE（SET 求值于旧行；改主键 =
 * delete+insert）、DELETE、CREATE TABLE。所有写操作自动提交（引擎内 WAL-first）。
 * <p>
 * 事务（P9）：BEGIN/COMMIT/ROLLBACK 直通引擎 {@link TransactionalEngine}；引擎不支持事务时抛
 * {@link SqlExecException}。提交冲突（first-committer-wins，row_mvcc）包装为 SqlExecException。
 */
public final class Executor {

    private final StorageEngine engine;
    /** RESTORE 目标引擎打开器（P20）：按当前引擎同构重建；外部可经构造器注入。 */
    private final Restore.EngineOpener engineOpener;
    /** P28 系统配置（information_schema.system_config / SHOW VARIABLES 数据源）；可为 null = 空配置。 */
    private final Config config;
    /** P28 信息模式注册表（SELECT information_schema.* 虚拟表数据源）。 */
    private final InfoSchema infoSchema;
    private final SequenceManager sequenceManager;
    private final ConstraintManager constraints; // P26 约束强制（UNIQUE/外键级联）
    private final SessionState session; // 默认会话状态（无网络层时复用；网络层经 runInSession 换连接级实例）
    final EventScheduler eventScheduler; // P26 事件调度器（懒建调度线程，定义持久化到引擎数据目录；包私有供测试钩子）
    /** P21 存储过程/函数注册表（procedures.bin 持久化，重启重新解析重建；引擎无数据目录则纯内存）。 */
    final ProcedureManager procedureManager;
    /** P21 视图注册表（views.bin 持久化，重启重新解析重建；引擎无数据目录则纯内存）。 */
    final ViewManager viewManager;
    /** P21 触发器注册表（triggers.bin 持久化，重启重新解析重建；引擎无数据目录则纯内存）。 */
    final TriggerManager triggerManager;
    /** P21 触发器递归深度（防无限递归触发器）。 */
    private static final int MAX_TRIGGER_DEPTH = 32;
    private final ThreadLocal<Integer> triggerDepth = new ThreadLocal<Integer>() {
        @Override
        protected Integer initialValue() {
            return 0;
        }
    };
    /** #48：语句嵌套深度（触发器/过程内嵌 DML）——仅最外层语句重置语句级撤销范围与 RC 快照。 */
    private final ThreadLocal<Integer> statementDepth = new ThreadLocal<Integer>() {
        @Override
        protected Integer initialValue() {
            return 0;
        }
    };
    /** 本 Executor 已注册的 UDF 名（小写）——DROP FUNCTION 时据此卸载 FunctionRegistry 条目。 */
    private final Set<String> udfNames = new HashSet<>();
    /** P13 访问控制：认证/授权/RLS/脱敏（权限目录持久化 auth.bin，引擎无数据目录则纯内存）。 */
    final AccessController accessController;

    public Executor(StorageEngine engine) {
        this(engine, null, null);
    }

    /** 带 RESTORE 引擎打开器的构造（P20）：RESTORE DATABASE 用它按目标目录重建同构引擎。 */
    public Executor(StorageEngine engine, Restore.EngineOpener engineOpener) {
        this(engine, engineOpener, null);
    }

    /** 全参构造（P28）：{@code config} 供 information_schema 系统配置视图 / SHOW VARIABLES 使用。 */
    public Executor(StorageEngine engine, Restore.EngineOpener engineOpener, Config config) {
        if (engine == null) {
            throw new IllegalArgumentException("engine must be non-null");
        }
        // P28 多库：引擎有数据目录时包装为路由引擎（裸表名→根引擎，db.table→命名库子引擎）
        if (engine.dataDirectory() != null) {
            engine = new MultiDbEngine(engine, engine.dataDirectory());
        }
        this.engine = engine;
        this.config = config;
        this.engineOpener = engineOpener != null ? engineOpener : defaultOpener(engine);
        SequenceStore store = engine instanceof SequenceStore ? (SequenceStore) engine : new NoopSequenceStore();
        this.sequenceManager = new SequenceManager(store);
        // 清理崩溃遗留的孤儿隐式序列（表已不存在但 sequences.bin 仍留条目）
        this.sequenceManager.reconcile(engine.tableNames());
        this.constraints = new ConstraintManager(engine);
        this.session = new SessionState();
        // P26 事件调度器：事件定义持久化于引擎数据目录 events.bin（无持久化目录 → 纯内存事件）
        this.eventScheduler = new EventScheduler(engine.dataDirectory(), this::execute);
        // P21 存储过程/函数：procedures.bin 持久化，重启重新解析重建（无持久化目录 → 纯内存）
        this.procedureManager = new ProcedureManager(engine.dataDirectory(), this::parseProcedureSql);
        // P21 视图：views.bin 持久化（无持久化目录 → 纯内存）
        this.viewManager = new ViewManager(engine.dataDirectory(), this::parseProcedureSql);
        // P21 触发器：triggers.bin 持久化（无持久化目录 → 纯内存）
        this.triggerManager = new TriggerManager(engine.dataDirectory(), this::parseProcedureSql);
        // P13 权限目录：auth.bin 于引擎数据目录（row_mvcc 等无数据目录 → 纯内存）
        Path authFile = engine.dataDirectory() != null ? engine.dataDirectory().resolve("auth.bin") : null;
        this.accessController = new AccessController(new UserManager(new AuthStore(authFile)), new Authenticator());
        // P28 信息模式：与各权威文件/Config 同源，查询时即时生成虚拟表行
        this.infoSchema = new InfoSchema(engine, config, accessController, sequenceManager,
                eventScheduler, viewManager, triggerManager, procedureManager);
    }

    /** P13 当前会话状态：优先取线程绑定上下文（网络/Web 层连接级实例），否则默认会话。 */
    private SessionState currentSession() {
        ExecContext ctx = ExecContext.current();
        return ctx != null ? ctx.session() : session;
    }

    /** P13 当前会话用户名（匿名返回 null，供 Shell 提示符等入口展示）。 */
    public String currentUserName() {
        User u = currentSession().user();
        return u == null ? null : u.name();
    }

    /** P13 访问控制器（Web 登录/授权入口共用同一权限目录）。 */
    public AccessController accessController() {
        return accessController;
    }

    /** 底层存储引擎（P28 起可能是 {@link MultiDbEngine} 路由包装）；测试/工具用。 */
    public StorageEngine engine() {
        return engine;
    }

    /** P28 信息模式注册表（P34 Web EXPLAIN 物理计划用）。 */
    public InfoSchema infoSchema() {
        return infoSchema;
    }

    /** RESTORE 目标引擎打开器：mix 按 defaultEngine 重建协调器，单引擎按引擎名走注册表。 */
    private static Restore.EngineOpener defaultOpener(StorageEngine engine) {
        // P28 多库：包装引擎取回根引擎决定同构重建
        StorageEngine root = engine instanceof MultiDbEngine ? ((MultiDbEngine) engine).rootEngine() : engine;
        if (root instanceof MixStorageEngine) {
            MixStorageEngine mix = (MixStorageEngine) root;
            String def = mix.defaultEngine();
            return dbPath -> MixStorageEngine.create(def, EngineContext.of(dbPath));
        }
        return dbPath -> EngineRegistry.create(root.engineName(), EngineContext.of(dbPath));
    }

    /** 便捷入口：解析并执行一条 SQL。 */
    public QueryResult execute(String sql) {
        // P21 方言：按当前会话方言解析（SET DIALECT 影响词法/语法微调）
        return execute(Parser.parse(sql, currentSession().dialect()));
    }

    /**
     * 在指定会话状态上下文中执行任务（P23 网络层）：临时把线程的 {@link ExecContext}
     * 换成连接级 {@code SessionState}（LAST_INSERT_ID/CURRVAL 按连接隔离），执行后还原。
     */
    public <T> T runInSession(SessionState state, Supplier<T> task) {
        ExecContext prev = ExecContext.bind(new ExecContext(sequenceManager, state != null ? state : session));
        Executor prevEx = ExprEvaluator.setCurrentExecutor(this);
        try {
            return task.get();
        } finally {
            ExprEvaluator.setCurrentExecutor(prevEx);
            ExecContext.bind(prev);
        }
    }

    /** 执行已解析语句（绑定执行上下文：序列/会话状态供表达式求值器访问）。 */
    public QueryResult execute(Statement stmt) {
        ExecContext existing = ExecContext.current();
        if (existing != null) {
            return execWithCurrent(stmt); // 已绑定（runInSession / 外层）——直接复用
        }
        ExecContext prev = ExecContext.bind(new ExecContext(sequenceManager, session));
        try {
            return execWithCurrent(stmt);
        } finally {
            ExecContext.bind(prev);
        }
    }

    /** F2 子查询求值上下文：绑定当前执行器到线程（ExprEvaluator 经 {@code currentExecutor()} 回调）。 */
    private QueryResult execWithCurrent(Statement stmt) {
        Executor prev = ExprEvaluator.setCurrentExecutor(this);
        try {
            return executeInner(stmt);
        } finally {
            ExprEvaluator.setCurrentExecutor(prev);
        }
    }

    private QueryResult executeInner(Statement stmt) {
        // B1-3：每次语句（含触发器/过程嵌套）清空子查询缓存
        ExprEvaluator.beginStatement();
        int depth = statementDepth.get();
        if (depth == 0 && engine instanceof TransactionalEngine) {
            // #23 B2 + #48：仅最外层语句刷新 RC 快照（语句级一致性）并重置语句级撤销范围；
            // 触发器/过程内嵌语句共享外层语句的原子范围——旧实现嵌套 beginStatement 覆写撤销日志，
            // 导致外层语句报错时其内嵌语句前写入无法回滚。
            ((TransactionalEngine) engine).beginStatement();
        }
        statementDepth.set(depth + 1);
        try {
            return dispatchStatement(stmt);
        } finally {
            statementDepth.set(depth);
        }
    }

    private QueryResult dispatchStatement(Statement stmt) {
        if (stmt instanceof DatabaseStmt) {
            ddlCommit(); // 建/删库：DDL 隐式提交（MySQL 语义）
            return executeDatabase((DatabaseStmt) stmt);
        }
        if (stmt instanceof UseStmt) {
            return executeUse((UseStmt) stmt);
        }
        if (stmt instanceof ShowStmt) {
            return executeShow((ShowStmt) stmt);
        }
        if (stmt instanceof SelectStmt) {
            return executeSelect((SelectStmt) stmt);
        }
        if (stmt instanceof UnionStmt) {
            return executeUnion((UnionStmt) stmt);
        }
        if (stmt instanceof WithStmt) {
            return executeWith((WithStmt) stmt);
        }
        if (stmt instanceof InsertStmt) {
            return executeInsert((InsertStmt) stmt);
        }
        if (stmt instanceof UpdateStmt) {
            return executeUpdate((UpdateStmt) stmt);
        }
        if (stmt instanceof DeleteStmt) {
            return executeDelete((DeleteStmt) stmt);
        }
        if (stmt instanceof CreateTableStmt) {
            ddlCommit(); // MySQL 语义：DDL 隐式提交未决事务
            return executeCreateTable((CreateTableStmt) stmt);
        }
        if (stmt instanceof DropTableStmt) {
            ddlCommit();
            return executeDropTable((DropTableStmt) stmt);
        }
        if (stmt instanceof TruncateStmt) {
            ddlCommit();
            return executeTruncate((TruncateStmt) stmt);
        }
        if (stmt instanceof RenameTableStmt) {
            ddlCommit();
            return executeRenameTable((RenameTableStmt) stmt);
        }
        if (stmt instanceof AlterTableStmt) {
            ddlCommit();
            return executeAlterTable((AlterTableStmt) stmt);
        }
        if (stmt instanceof CreateIndexStmt) {
            ddlCommit();
            return executeCreateIndex((CreateIndexStmt) stmt);
        }
        if (stmt instanceof DropIndexStmt) {
            ddlCommit();
            return executeDropIndex((DropIndexStmt) stmt);
        }
        if (stmt instanceof SequenceStmt) {
            ddlCommit();
            return executeSequence((SequenceStmt) stmt);
        }
        if (stmt instanceof EventStmt) {
            ddlCommit();
            return executeEvent((EventStmt) stmt);
        }
        if (stmt instanceof TransactionStmt) {
            return executeTransaction((TransactionStmt) stmt);
        }
        if (stmt instanceof ExplainStmt) {
            return executeExplain((ExplainStmt) stmt);
        }
        if (stmt instanceof BackupStmt) {
            return executeBackup((BackupStmt) stmt);
        }
        if (stmt instanceof RestoreStmt) {
            return executeRestore((RestoreStmt) stmt);
        }
        if (stmt instanceof FlashbackStmt) {
            return executeFlashback((FlashbackStmt) stmt);
        }
        if (stmt instanceof PurgeBinlogStmt) {
            return executePurgeBinlog((PurgeBinlogStmt) stmt);
        }
        if (stmt instanceof LoginStmt) {
            return executeLogin((LoginStmt) stmt);
        }
        if (stmt instanceof LogoutStmt) {
            return executeLogout((LogoutStmt) stmt);
        }
        if (stmt instanceof AccountStmt) {
            return executeAccount((AccountStmt) stmt);
        }
        if (stmt instanceof GrantStmt) {
            return executeGrant((GrantStmt) stmt);
        }
        if (stmt instanceof PolicyStmt) {
            return executePolicy((PolicyStmt) stmt);
        }
        if (stmt instanceof MaskStmt) {
            return executeMask((MaskStmt) stmt);
        }
        if (stmt instanceof SetDialectStmt) {
            return executeSetDialect((SetDialectStmt) stmt);
        }
        if (stmt instanceof ProcedureStmt) {
            ddlCommit(); // CREATE/DROP PROCEDURE|FUNCTION：隐式提交（MySQL 语义）
            return executeProcedure((ProcedureStmt) stmt);
        }
        if (stmt instanceof CallStmt) {
            return executeCall((CallStmt) stmt);
        }
        if (stmt instanceof ViewStmt) {
            ddlCommit(); // CREATE/DROP/REFRESH VIEW：隐式提交（MySQL 语义）
            return executeView((ViewStmt) stmt);
        }
        if (stmt instanceof TriggerStmt) {
            ddlCommit(); // CREATE/DROP TRIGGER：隐式提交（MySQL 语义）
            return executeTrigger((TriggerStmt) stmt);
        }
        throw new SqlExecException("unsupported statement: " + stmt);
    }

    // ==================== P28 多库（CREATE/DROP DATABASE / USE / SHOW） ====================

    /** 包装的路由引擎；仅当引擎有数据目录时可用（否则抛错）。 */
    private MultiDbEngine multiDb() {
        if (!(engine instanceof MultiDbEngine)) {
            throw new SqlExecException(
                    "multi-database operations require a persistent engine (got: " + engine.engineName() + ")");
        }
        return (MultiDbEngine) engine;
    }

    /** 当前库限定（P28）：裸表名 → {@code db.} 前缀；已限定名原样返回。 */
    private String qualify(String table) {
        if (table == null || NameUtil.hasDb(table)) {
            return table;
        }
        String cur = currentSession().currentDatabase();
        return (cur != null && !cur.isEmpty()) ? cur + "." + table : table;
    }

    /** CREATE/DROP DATABASE：库目录建/删（建库空目录、删库递归删 + 目录条目）。 */
    private QueryResult executeDatabase(DatabaseStmt stmt) {
        MultiDbEngine mdb = multiDb();
        DatabaseCatalog catalog = mdb.catalog();
        String name = stmt.name().toLowerCase(Locale.ROOT);
        if (stmt.action() == DatabaseStmt.Action.CREATE) {
            if (catalog.exists(name)) {
                if (stmt.ifNotExists()) {
                    return QueryResult.ok(0, "CREATE DATABASE " + name);
                }
                throw new SqlExecException(ErrorCode.DATABASE_EXISTS, "database already exists: " + name);
            }
            DbMode mode = stmt.mode() != null ? DbMode.fromName(stmt.mode()) : MultiDbEngine.rootMode(mdb.rootEngine());
            // P33：DEFAULT ENGINE= 必须经 SPI 注册（未注册引擎报错）
            if (stmt.defaultEngine() != null
                    && !EngineRegistry.isRegistered(stmt.defaultEngine().toLowerCase(Locale.ROOT))) {
                throw new SqlExecException("unknown or unsupported engine: " + stmt.defaultEngine());
            }
            try {
                catalog.create(name, mode, stmt.defaultEngine());
            } catch (IllegalArgumentException e) {
                throw new SqlExecException(ErrorCode.DATABASE_EXISTS, e.getMessage());
            }
            return QueryResult.ok(0, "CREATE DATABASE " + name);
        }
        // DROP
        if (!catalog.exists(name)) {
            if (stmt.ifExists()) {
                return QueryResult.ok(0, "DROP DATABASE " + name);
            }
            throw new SqlExecException(ErrorCode.DATABASE_NOT_FOUND, "unknown database: " + name);
        }
        mdb.closeDatabase(name);
        deleteRecursive(catalog.subPath(name));
        catalog.drop(name);
        // 会话当前库若被删则回落默认根库
        String cur = currentSession().currentDatabase();
        if (cur != null && cur.equalsIgnoreCase(name)) {
            currentSession().setCurrentDatabase(null);
        }
        return QueryResult.ok(0, "DROP DATABASE " + name);
    }

    /** USE：切换会话当前库（information_schema 或已建库）。 */
    private QueryResult executeUse(UseStmt stmt) {
        String name = stmt.name().toLowerCase(Locale.ROOT);
        if ("information_schema".equals(name)) {
            currentSession().setCurrentDatabase(name);
            return QueryResult.ok(0, "USE " + name);
        }
        if (!multiDb().catalog().exists(name)) {
            throw new SqlExecException(ErrorCode.DATABASE_NOT_FOUND, "unknown database: " + name);
        }
        currentSession().setCurrentDatabase(name);
        return QueryResult.ok(0, "USE " + name);
    }

    /** SHOW：信息模式视图查询的语法糖（单列/多列结果复用查询管线）。 */
    private QueryResult executeShow(ShowStmt stmt) {
        switch (stmt.kind()) {
            case DATABASES:
                return databasesRows();
            case TABLES: {
                List<String> names = tablesIn(stmt.database());
                Collections.sort(names);
                if (stmt.like() != null) {
                    names.removeIf(n -> !likeMatch(n, stmt.like()));
                }
                String db = stmt.database() != null ? stmt.database()
                        : currentSession().currentDatabase();
                return stringRows("Tables_in_" + (db == null ? "db" : db), names);
            }
            case COLUMNS: {
                String table = stmt.table();
                if (stmt.database() != null) {
                    table = stmt.database() + "." + table;
                }
                Schema s = requireSchema(table);
                List<String[]> rows = new ArrayList<>();
                for (int i = 0; i < s.columnCount(); i++) {
                    Schema.Column c = s.column(i);
                    rows.add(new String[]{c.name(), c.type().name(), i == s.primaryKeyIndex() ? "PRI" : ""});
                }
                return stringMatrix("Field", "Type", "Key", rows);
            }
            case ENGINES: {
                // P33：SPI 全部引擎 + 能力矩阵（Engine, Support, Comment, Transactions, Features）
                List<String> cols = Arrays.asList("Engine", "Support", "Comment", "Transactions", "Features");
                List<String> types = java.util.Collections.nCopies(cols.size(), "VARCHAR");
                List<String> names = new ArrayList<>(EngineRegistry.engineNames());
                Collections.sort(names);
                List<Object[]> rows = new ArrayList<>();
                for (String n : names) {
                    EngineProvider p = EngineRegistry.provider(n);
                    EngineCapability cap = p.capability();
                    rows.add(new Object[]{n, "YES", p.comment(),
                            cap.supports(EngineCapability.Capability.TRANSACTIONS) ? "YES" : "NO",
                            cap.features()});
                }
                return QueryResult.query(cols, types, rows);
            }
            case USERS:
                return userRows();
            case GRANTS:
                return grantRows(stmt.user());
            case VARIABLES:
                return variableRows(stmt.like());
            default:
                throw new SqlExecException("unsupported SHOW: " + stmt);
        }
    }

    /** SHOW DATABASES：已建库 + 内置 information_schema。 */
    private QueryResult databasesRows() {
        List<String> names = new ArrayList<>();
        if (engine instanceof MultiDbEngine) {
            names.addAll(((MultiDbEngine) engine).catalog().names());
        }
        names.add("information_schema");
        Collections.sort(names);
        return stringRows("Database", names);
    }

    /** SHOW TABLES [FROM db]：目标库引擎表清单（db 缺省 = 会话当前库，再缺省 = 根库）。 */
    private List<String> tablesIn(String db) {
        List<String> names = new ArrayList<>();
        if (db != null && db.isEmpty()) {
            db = null;
        }
        if (db != null && db.equalsIgnoreCase(InfoSchema.DB)) {
            names.addAll(infoSchema.tableNames());
        } else if (db != null) {
            names.addAll(multiDb().engineFor(db.toLowerCase(Locale.ROOT)).tableNames());
        } else if (engine instanceof MultiDbEngine) {
            names.addAll(((MultiDbEngine) engine).rootEngine().tableNames());
        } else {
            names.addAll(engine.tableNames());
        }
        return names;
    }

    /** SHOW USERS：用户 + 启用状态 + 角色。 */
    private QueryResult userRows() {
        accessController.requireAuth(currentSession());
        List<String[]> rows = new ArrayList<>();
        for (User u : accessController.users().allUsers()) {
            rows.add(new String[]{u.name(), u.active() ? "Y" : "N", joinRoles(u.roles())});
        }
        return stringMatrix("User", "Active", "Roles", rows);
    }

    /** SHOW GRANTS [FOR user]：各角色权限（GRANT ... ON ...）。 */
    private QueryResult grantRows(String user) {
        accessController.requireAuth(currentSession());
        List<String> lines = new ArrayList<>();
        UserManager users = accessController.users();
        if (user != null) {
            // 单用户：列出该用户全部角色的权限（'u'@'host' → 取用户名部分；host 尚未建模）
            String uname = user;
            int at = user.indexOf('@');
            if (at >= 0) {
                uname = user.substring(0, at);
            }
            User u = users.user(uname);
            if (u == null) {
                throw new SqlExecException("no such user: " + uname);
            }
            for (String rn : u.roles()) {
                Role r = users.role(rn);
                if (r != null) {
                    for (Privilege p : r.privileges()) {
                        lines.add("GRANT " + p);
                    }
                }
            }
        } else {
            for (Role r : users.allRoles()) {
                for (Privilege p : r.privileges()) {
                    lines.add("GRANT " + p + " TO ROLE " + r.name());
                }
            }
        }
        Collections.sort(lines);
        return stringRows("Grants", lines);
    }

    /** SHOW VARIABLES [LIKE 'pat']：系统配置键值。 */
    private QueryResult variableRows(String like) {
        Map<String, String> vars = config == null ? new HashMap<String, String>() : config.asMap();
        List<String[]> rows = new ArrayList<>();
        for (Map.Entry<String, String> e : vars.entrySet()) {
            if (like != null && !likeMatch(e.getKey(), like)) {
                continue;
            }
            rows.add(new String[]{e.getKey(), e.getValue()});
        }
        return stringMatrix("Variable_name", "Value", null, rows);
    }

    /** SQL LIKE → 正则（% 任意串、_ 单字符；大小写不敏感匹配）。 */
    private static boolean likeMatch(String value, String pattern) {
        StringBuilder re = new StringBuilder("(?i)");
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            switch (c) {
                case '%':
                    re.append(".*");
                    break;
                case '_':
                    re.append('.');
                    break;
                default:
                    re.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return value != null && Pattern.matches(re.toString(), value);
    }

    /** 单列字符串结果。 */
    private static QueryResult stringRows(String column, List<String> values) {
        List<String[]> rows = new ArrayList<>();
        for (String v : values) {
            rows.add(new String[]{v});
        }
        return stringMatrix(column, null, null, rows);
    }

    /** 多列字符串结果（列名/类型均为 VARCHAR；列数由首个非空行决定）。 */
    private static QueryResult stringMatrix(String c1, String c2, String c3, List<String[]> rows) {
        List<String> cols = new ArrayList<>();
        List<String> types = new ArrayList<>();
        if (c1 != null) {
            cols.add(c1);
            types.add("VARCHAR");
        }
        if (c2 != null) {
            cols.add(c2);
            types.add("VARCHAR");
        }
        if (c3 != null) {
            cols.add(c3);
            types.add("VARCHAR");
        }
        List<Object[]> out = new ArrayList<>();
        for (String[] r : rows) {
            out.add(new Object[]{r[0], r.length > 1 ? r[1] : null, r.length > 2 ? r[2] : null});
        }
        return QueryResult.query(cols, types, out);
    }

    private static String joinRoles(Set<String> roles) {
        List<String> sorted = new ArrayList<>(roles);
        Collections.sort(sorted);
        return String.join(",", sorted);
    }

    /** 递归删除目录（DROP DATABASE；目录不存在静默）。 */
    private static void deleteRecursive(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try {
            Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException e) {
            throw new SqlExecException("cannot delete database directory: " + dir, e);
        }
    }

    // ==================== P21 存储过程 / 存储函数 ====================

    /** procedures.bin 重启重解析入口（DIATOM 方言，CREATE 文本与解析互为逆）。 */
    private Statement parseProcedureSql(String sql) {
        return Parser.parse(sql);
    }

    /** CREATE/DROP PROCEDURE|FUNCTION：注册/注销过程与 UDF。 */
    private QueryResult executeProcedure(ProcedureStmt stmt) {
        if (stmt.action() == ProcedureStmt.Action.DROP) {
            try {
                procedureManager.drop(stmt.kind(), stmt.name());
            } catch (IllegalArgumentException e) {
                throw new SqlExecException(e.getMessage());
            }
            if (stmt.kind() == ProcedureStmt.Kind.FUNCTION && udfNames.remove(stmt.name())) {
                FunctionRegistry.unregister(stmt.name());
            }
            return QueryResult.ok(0, "DROP " + stmt.kind().name().toLowerCase(Locale.ROOT) + " " + stmt.name());
        }
        if (procedureManager.exists(stmt.kind(), stmt.name())) {
            throw new SqlExecException(stmt.kind() + " already exists: " + stmt.name());
        }
        procedureManager.create(stmt);
        if (stmt.kind() == ProcedureStmt.Kind.FUNCTION) {
            udfNames.add(stmt.name());
            FunctionRegistry.register(stmt.name(), new FunctionRegistry.ScalarFunction() {
                @Override
                public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                    return callFunction(stmt.name(), args, tuple, aliases);
                }
            });
        }
        return QueryResult.ok(0, "CREATE " + stmt.kind().name().toLowerCase(Locale.ROOT) + " " + stmt.name());
    }

    /** UDF 求值：查函数定义，求实参，建新帧绑定参数并运行函数体，回传 RETURN 值。 */
    private Object callFunction(String name, List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
        Procedure proc = procedureManager.lookup(ProcedureStmt.Kind.FUNCTION, name);
        if (proc == null) {
            throw new SqlExecException(com.github.obhen233.type.errorcode.ErrorCode.FUNCTION_NOT_FOUND,
                    "unknown function: " + name);
        }
        List<ProcedureStmt.Param> params = proc.params();
        if (args.size() != params.size()) {
            throw new SqlExecException("function " + name + " expects " + params.size()
                    + " argument(s), got " + args.size());
        }
        Object[] argVals = new Object[args.size()];
        for (int i = 0; i < args.size(); i++) {
            argVals[i] = ExprEvaluator.eval(args.get(i), tuple, aliases);
        }
        ProcExecutor frame = new ProcExecutor(this, procedureManager);
        frame.bindParams(proc, argVals);
        return frame.run(proc.body());
    }

    /** CALL 存储过程：建根帧绑定实参并运行；SIGNAL 沿链传播（SqlExecException）。 */
    private QueryResult executeCall(CallStmt stmt) {
        Procedure proc = procedureManager.lookup(ProcedureStmt.Kind.PROCEDURE, stmt.name());
        if (proc == null) {
            throw new SqlExecException("no such procedure: " + stmt.name());
        }
        List<ProcedureStmt.Param> params = proc.params();
        List<Expression> args = stmt.args();
        if (args.size() != params.size()) {
            throw new SqlExecException("procedure " + stmt.name() + " expects " + params.size()
                    + " argument(s), got " + args.size());
        }
        // 根帧：OUT 实参求值后不回写（无会话变量），IN/INOUT 用表达式值
        Object[] argVals = new Object[args.size()];
        for (int i = 0; i < params.size(); i++) {
            argVals[i] = params.get(i).direction() == ProcedureStmt.Direction.OUT
                    ? null : ExprEvaluator.eval(args.get(i), Tuple.EMPTY);
        }
        ProcExecutor frame = new ProcExecutor(this, procedureManager);
        frame.bindParams(proc, argVals);
        frame.run(proc.body());
        return QueryResult.ok(0, "CALL " + stmt.name());
    }

    // ==================== P21 视图 ====================

    /** CREATE [OR REPLACE] [MATERIALIZED] VIEW / DROP VIEW / REFRESH MATERIALIZED VIEW。 */
    private QueryResult executeView(ViewStmt stmt) {
        switch (stmt.action()) {
            case CREATE: {
                // 视图名与表同名冲突（MySQL：视图与表共享命名空间）
                if (engine.schema(stmt.name()) != null) {
                    throw new SqlExecException("table already exists: " + stmt.name());
                }
                QueryResult materialized = null;
                if (stmt.materialized()) {
                    materialized = executeSelectWithCtes(stmt.select(), null);
                }
                try {
                    viewManager.create(stmt, materialized);
                } catch (IllegalArgumentException e) {
                    throw new SqlExecException(e.getMessage());
                }
                return QueryResult.ok(0, "CREATE " + (stmt.materialized() ? "MATERIALIZED " : "") + "VIEW " + stmt.name());
            }
            case DROP: {
                try {
                    viewManager.drop(stmt.name());
                } catch (IllegalArgumentException e) {
                    throw new SqlExecException(e.getMessage());
                }
                return QueryResult.ok(0, "DROP VIEW " + stmt.name());
            }
            case REFRESH: {
                View v = viewManager.lookup(stmt.name());
                if (v == null) {
                    throw new SqlExecException("no such view: " + stmt.name());
                }
                if (!v.materialized()) {
                    throw new SqlExecException("cannot refresh non-materialized view: " + stmt.name());
                }
                QueryResult r = executeSelectWithCtes(v.select(), null);
                viewManager.refresh(v, r);
                return QueryResult.ok(0, "REFRESH MATERIALIZED VIEW " + stmt.name());
            }
            default:
                throw new SqlExecException("unsupported view action: " + stmt.action());
        }
    }

    /** DML 目标为可更新视图 → 重写为底层表语句。不可更新视图拒绝。 */
    private View viewTarget(String table) {
        View v = viewManager.lookup(table);
        if (v != null && !v.isUpdatable(engine)) {
            throw new SqlExecException("view " + v.name() + " is not updatable");
        }
        return v;
    }

    /** INSERT INTO view → INSERT INTO base（列名映射到基表列）。 */
    private InsertStmt rewriteViewInsert(InsertStmt stmt, View view) {
        Map<String, String> mapping = view.columnMapping(engine);
        List<String> baseCols = new ArrayList<>();
        if (stmt.columns().isEmpty()) {
            for (Map.Entry<String, String> e : mapping.entrySet()) {
                baseCols.add(e.getValue());
            }
        } else {
            for (String c : stmt.columns()) {
                String base = mapping.get(c.toLowerCase(Locale.ROOT));
                if (base == null) {
                    throw new SqlExecException("unknown column '" + c + "' in view " + view.name());
                }
                baseCols.add(base);
            }
        }
        return new InsertStmt(view.baseTable(), baseCols, stmt.rows());
    }

    /** UPDATE view → UPDATE base（SET 目标/WHERE 列映射 + 并入视图过滤）。 */
    private UpdateStmt rewriteViewUpdate(UpdateStmt stmt, View view) {
        Map<String, String> mapping = view.columnMapping(engine);
        List<UpdateStmt.Assignment> as = new ArrayList<>();
        for (UpdateStmt.Assignment a : stmt.assignments()) {
            String base = mapping.get(a.column().toLowerCase(Locale.ROOT));
            if (base == null) {
                throw new SqlExecException("unknown column '" + a.column() + "' in view " + view.name());
            }
            as.add(new UpdateStmt.Assignment(base, rewriteViewExpr(a.value(), view, mapping)));
        }
        Expression where = combineWhere(view.select().where(),
                rewriteViewExpr(stmt.where(), view, mapping));
        return new UpdateStmt(view.baseTable(), as, where);
    }

    /** DELETE FROM view → DELETE FROM base（WHERE 列映射 + 并入视图过滤）。 */
    private DeleteStmt rewriteViewDelete(DeleteStmt stmt, View view) {
        Expression where = combineWhere(view.select().where(),
                rewriteViewExpr(stmt.where(), view, view.columnMapping(engine)));
        return new DeleteStmt(view.baseTable(), where);
    }

    /** 视图过滤与用户过滤 AND 合并。 */
    private static Expression combineWhere(Expression a, Expression b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return new BinaryExpr(TokenType.AND, a, b);
    }

    /**
     * 表达式列引用重写：视图列（未限定或限视图名）→ 基表列。视图 WHERE 直接引用基表列，
     * 不经过本方法（并入时保持原样）。
     */
    private static Expression rewriteViewExpr(Expression e, View view, Map<String, String> mapping) {
        if (e == null) {
            return null;
        }
        if (e instanceof ColumnRefExpr) {
            ColumnRefExpr ref = (ColumnRefExpr) e;
            if (ref.table() != null && !ref.table().equalsIgnoreCase(view.name())) {
                throw new SqlExecException("unknown column reference " + e + " in view " + view.name());
            }
            String base = mapping.get(ref.column().toLowerCase(Locale.ROOT));
            if (base == null) {
                throw new SqlExecException("unknown column '" + ref.column() + "' in view " + view.name());
            }
            return new ColumnRefExpr(null, base);
        }
        if (e instanceof BinaryExpr) {
            BinaryExpr b = (BinaryExpr) e;
            return new BinaryExpr(b.op(), rewriteViewExpr(b.left(), view, mapping),
                    rewriteViewExpr(b.right(), view, mapping));
        }
        if (e instanceof UnaryExpr) {
            UnaryExpr u = (UnaryExpr) e;
            return new UnaryExpr(u.op(), rewriteViewExpr(u.operand(), view, mapping));
        }
        if (e instanceof LikeExpr) {
            LikeExpr l = (LikeExpr) e;
            return new LikeExpr(rewriteViewExpr(l.left(), view, mapping),
                    rewriteViewExpr(l.right(), view, mapping), l.negated(), l.caseInsensitive());
        }
        if (e instanceof FuncCallExpr) {
            FuncCallExpr f = (FuncCallExpr) e;
            List<Expression> args = new ArrayList<>(f.args().size());
            for (Expression a : f.args()) {
                args.add(rewriteViewExpr(a, view, mapping));
            }
            return new FuncCallExpr(f.name(), args);
        }
        if (e instanceof CastExpr) {
            CastExpr c = (CastExpr) e;
            return new CastExpr(rewriteViewExpr(c.source(), view, mapping), c.type(), c.length(), c.charset());
        }
        // Literal / Star / 其它无列引用表达式：原样通过
        return e;
    }

    // ==================== P21 触发器 ====================

    /** CREATE/DROP TRIGGER：注册/注销触发器定义。 */
    private QueryResult executeTrigger(TriggerStmt stmt) {
        if (stmt.action() == TriggerStmt.Action.DROP) {
            try {
                triggerManager.drop(stmt.name());
            } catch (IllegalArgumentException e) {
                throw new SqlExecException(e.getMessage());
            }
            return QueryResult.ok(0, "DROP TRIGGER " + stmt.name());
        }
        // CREATE：触发表必须存在（触发器只挂真实表，不挂视图）；表名限定到当前库（P28 多库，
        // 与 DML 触发路径 fireBefore/fireAfter 用的 qualify 表名一致，否则多库下触发器永不触发）
        String table = qualify(stmt.table());
        if (engine.schema(table) == null) {
            throw new SqlExecException(ErrorCode.TABLE_NOT_FOUND, "no such table: " + table);
        }
        try {
            triggerManager.create(new TriggerStmt(stmt.name(), stmt.timing(), stmt.event(), table, stmt.body()));
        } catch (IllegalArgumentException e) {
            throw new SqlExecException(e.getMessage());
        }
        return QueryResult.ok(0, "CREATE TRIGGER " + stmt.name());
    }

    /** BEFORE 触发器：NEW 可改（回写返回），OLD 只读。 */
    private byte[][] fireBefore(String table, TriggerStmt.Event event, byte[][] newVals, byte[][] oldVals) {
        return runTriggers(table, TriggerStmt.Timing.BEFORE, event, newVals, oldVals);
    }

    /** AFTER 触发器：NEW/OLD 均只读（在 DML 完成后调用）。 */
    private void fireAfter(String table, TriggerStmt.Event event, byte[][] newVals, byte[][] oldVals) {
        runTriggers(table, TriggerStmt.Timing.AFTER, event, newVals, oldVals);
    }

    /**
     * 跑某表某时机某事件的全部触发器（按名排序）。帧内 NEW/OLD 绑定为限定列元组，供
     * {@code NEW.col}/{@code OLD.col} 解析；BEFORE 触发器共享同一帧，链式修改 NEW
     * （后跑触发器看到前跑改后的行），结束后回读改写后的 NEW 行返回。
     */
    private byte[][] runTriggers(String table, TriggerStmt.Timing timing, TriggerStmt.Event event,
                                 byte[][] newVals, byte[][] oldVals) {
        List<Trigger> triggers = triggerManager.lookup(table, timing, event);
        if (triggers.isEmpty()) {
            return newVals;
        }
        if (triggerDepth.get() >= MAX_TRIGGER_DEPTH) {
            throw new SqlExecException("trigger recursion depth exceeded " + MAX_TRIGGER_DEPTH);
        }
        triggerDepth.set(triggerDepth.get() + 1);
        try {
            Schema s = requireSchema(table);
            ProcExecutor frame = new ProcExecutor(this, procedureManager);
            boolean writableNew = timing == TriggerStmt.Timing.BEFORE;
            if (newVals != null) {
                frame.bindRow("new", buildTriggerRowTuple(s, newVals, "new"), writableNew);
            }
            if (oldVals != null) {
                frame.bindRow("old", buildTriggerRowTuple(s, oldVals, "old"), false);
            }
            for (Trigger t : triggers) {
                frame.run(t.body());
            }
            Tuple modified = frame.rowValue("new");
            return modified == null ? newVals : encodeTriggerRow(s, modified);
        } finally {
            triggerDepth.set(triggerDepth.get() - 1);
        }
    }

    /** 触发器行绑定：byte[][] 行 → 限定列 Tuple（table=new/old，保留列字符集/排序规则）。 */
    private Tuple buildTriggerRowTuple(Schema s, byte[][] vals, String rowTable) {
        List<TupleSchema.Col> cols = new ArrayList<>(s.columnCount());
        List<Object> objs = new ArrayList<>(s.columnCount());
        for (int i = 0; i < s.columnCount(); i++) {
            Schema.Column c = s.column(i);
            cols.add(new TupleSchema.Col(rowTable, c.name(), c.type(), c.charset(), c.collation()));
            objs.add(Values.decode(c.type(), vals[i], c.charset()));
        }
        return new Tuple(new TupleSchema(cols), objs.toArray(new Object[0]));
    }

    /** 触发器修改后的 NEW 行 → byte[][]（重新编码回写存储）。 */
    private byte[][] encodeTriggerRow(Schema s, Tuple tuple) {
        byte[][] out = new byte[s.columnCount()][];
        for (int i = 0; i < s.columnCount(); i++) {
            Schema.Column c = s.column(i);
            out[i] = encodeColumn(c, tuple.get(i));
        }
        return out;
    }

    /** Row → byte[][] 拷贝（触发器 OLD 行绑定，避免共享引用被改）。 */
    private static byte[][] rowBytes(Row row, int n) {
        byte[][] out = new byte[n][];
        for (int i = 0; i < n; i++) {
            out[i] = row.get(i);
        }
        return out;
    }

    /** P21 SET DIALECT：改会话方言，影响后续语句解析。 */
    private QueryResult executeSetDialect(SetDialectStmt stmt) {
        currentSession().setDialect(stmt.dialect());
        return QueryResult.ok(0, "SET DIALECT = " + stmt.dialect().name().toLowerCase(Locale.ROOT));
    }

    /** 实际可用的事务接口：包装引擎取根引擎（根非事务引擎返回 null）；非包装引擎按 instanceof。 */
    private TransactionalEngine txEngine() {
        if (engine instanceof MultiDbEngine) {
            return ((MultiDbEngine) engine).rootEngine() instanceof TransactionalEngine
                    ? (TransactionalEngine) ((MultiDbEngine) engine).rootEngine() : null;
        }
        return engine instanceof TransactionalEngine ? (TransactionalEngine) engine : null;
    }

    /** B5-1 #30：是否允许二级索引访问路径——显式事务中禁用（row_disk 二级索引不经 overlay）。 */
    private boolean allowSecondaryIndex() {
        TransactionalEngine te = txEngine();
        return te == null || !te.inTransaction();
    }

    /** DDL 隐式提交（MySQL 语义）：若在事务中先提交，避免 DDL 与未决事务锁/overlay 纠缠。 */
    private void ddlCommit() {
        // #4 安全：DDL 属特权操作，启用认证（已有用户）后须先登录——引导期无用户时匿名放行。
        accessController.requireAuth(currentSession());
        TransactionalEngine te = txEngine();
        if (te != null && te.inTransaction()) {
            try {
                te.commit();
            } catch (java.io.IOException | IllegalStateException | CommitConflictException e) {
                throw new SqlExecException("DDL requires implicit commit; commit failed: " + e.getMessage(), e);
            }
        }
    }

    /** DROP TABLE（P23：级联删除表的隐式自增序列；P28 当前库限定）。 */
    private QueryResult executeDropTable(DropTableStmt stmt) {
        String table = qualify(stmt.table());
        requireSchema(table);
        engine.dropTable(table);
        sequenceManager.dropImplicitIfExists(table);
        return QueryResult.ok(0, "DROP TABLE " + table);
    }

    /** TRUNCATE TABLE（P28 当前库限定）。 */
    private QueryResult executeTruncate(TruncateStmt stmt) {
        String table = qualify(stmt.table());
        requireSchema(table);
        try {
            engine.truncate(table);
        } catch (UnsupportedOperationException e) {
            throw new SqlExecException("truncate not supported by " + engine.engineName(), e);
        }
        return QueryResult.ok(0, "TRUNCATE TABLE " + table);
    }

    /** RENAME TABLE a TO b（P23：级联重命名表的隐式自增序列；P28 当前库限定）。 */
    private QueryResult executeRenameTable(RenameTableStmt stmt) {
        String oldName = qualify(stmt.oldName());
        String newName = qualify(stmt.newName());
        requireSchema(oldName);
        // 先迁隐式序列（目标名已被占用会在此抛错，引擎未动，无需回滚）
        sequenceManager.renameImplicitIfExists(oldName, newName);
        try {
            engine.renameTable(oldName, newName);
        } catch (UnsupportedOperationException | IllegalArgumentException | IllegalStateException e) {
            // 引擎 rename 失败：把隐式序列名迁回，保持与表一致；保留原错误信息（含 cause）
            sequenceManager.renameImplicitIfExists(newName, oldName);
            throw new SqlExecException("renameTable failed: " + e.getMessage(), e);
        }
        return QueryResult.ok(0, "RENAME TABLE " + oldName + " TO " + newName);
    }

    /** ALTER TABLE：把 AST 动作映射为引擎 {@link AlterOp} 序列；成功后同步隐式自增序列（P23）。 */
    private QueryResult executeAlterTable(AlterTableStmt stmt) {
        String table = qualify(stmt.table());
        Schema s = requireSchema(table);
        List<AlterOp> ops = new ArrayList<>();
        // P23 自增列净效果：ALTER 成功后把隐式序列对齐最终自增列
        String curAuto = sequenceManager.autoColumn(table);
        String finalAuto = curAuto;
        boolean autoChanged = false;
        for (AlterTableStmt.Action a : stmt.actions()) {
            if (a instanceof AlterTableStmt.AddColumn) {
                CreateTableStmt.ColumnDef def = ((AlterTableStmt.AddColumn) a).column();
                if (def.autoIncrement()) {
                    validateAutoColumnDef(def);
                    if (finalAuto != null && !finalAuto.equalsIgnoreCase(def.name())) {
                        throw new SqlExecException("table '" + table + "' already has an AUTO_INCREMENT column");
                    }
                    finalAuto = def.name();
                    autoChanged = true;
                }
                ops.add(AlterOp.addColumn(resolveColumn(def, s, -1)));
            } else if (a instanceof AlterTableStmt.DropColumn) {
                String col = ((AlterTableStmt.DropColumn) a).column();
                if (finalAuto != null && finalAuto.equalsIgnoreCase(col)) {
                    finalAuto = null;
                    autoChanged = true;
                }
                ops.add(AlterOp.dropColumn(col));
            } else if (a instanceof AlterTableStmt.ModifyColumn) {
                CreateTableStmt.ColumnDef def = ((AlterTableStmt.ModifyColumn) a).column();
                if (def.autoIncrement()) {
                    validateAutoColumnDef(def);
                    if (finalAuto != null && !finalAuto.equalsIgnoreCase(def.name())) {
                        throw new SqlExecException("table '" + table + "' already has an AUTO_INCREMENT column");
                    }
                    finalAuto = def.name();
                    autoChanged = true;
                } else if (finalAuto != null && finalAuto.equalsIgnoreCase(def.name())) {
                    finalAuto = null;
                    autoChanged = true;
                }
                ops.add(AlterOp.modifyColumn(resolveColumn(def, s, s.indexOf(def.name()))));
            } else if (a instanceof AlterTableStmt.RenameColumn) {
                AlterTableStmt.RenameColumn rc = (AlterTableStmt.RenameColumn) a;
                if (finalAuto != null && finalAuto.equalsIgnoreCase(rc.oldName())) {
                    finalAuto = rc.newName();
                    autoChanged = true;
                }
                ops.add(AlterOp.renameColumn(rc.oldName(), rc.newName()));
            } else if (a instanceof AlterTableStmt.AddUnique) {
                // P26：ADD UNIQUE (col...) —— 校验现存行无重复值后追加约束
                List<String> cols = ((AlterTableStmt.AddUnique) a).columns();
                constraints.validateAddUnique(s, cols);
                ops.add(AlterOp.addUnique(cols));
            } else if (a instanceof AlterTableStmt.DropUnique) {
                // P26：DROP UNIQUE (col...) —— 引擎侧按列集合匹配移除
                ops.add(AlterOp.dropUnique(((AlterTableStmt.DropUnique) a).columns()));
            } else {
                throw new SqlExecException("unknown alter action: " + a);
            }
        }
        try {
            engine.alterTable(table, ops);
        } catch (UnsupportedOperationException e) {
            throw new SqlExecException("alterTable not supported by " + engine.engineName(), e);
        }
        if (autoChanged) {
            syncImplicitSequence(table, curAuto, finalAuto);
        }
        return QueryResult.ok(0, "ALTER TABLE " + table);
    }

    /** 把表隐式序列同步到最终自增列（cur → final）。 */
    private void syncImplicitSequence(String table, String curAuto, String finalAuto) {
        if (finalAuto == null) {
            sequenceManager.dropImplicitIfExists(table);
            return;
        }
        if (curAuto != null && curAuto.equalsIgnoreCase(finalAuto)) {
            sequenceManager.renameImplicitColumn(table, finalAuto); // 大小写/列改名：保留水位
            return;
        }
        sequenceManager.dropImplicitIfExists(table); // 换自增列：重置为新列从 1 开始
        sequenceManager.createImplicit(table, finalAuto);
    }

    /** CREATE INDEX（P28 当前库限定）。 */
    private QueryResult executeCreateIndex(CreateIndexStmt stmt) {
        String table = qualify(stmt.table());
        Schema s = requireSchema(table);
        if (s.indexOf(stmt.column()) < 0) {
            throw new SqlExecException("no such column: " + stmt.column() + " in " + table);
        }
        try {
            engine.createIndex(table, stmt.indexName(), stmt.column());
        } catch (UnsupportedOperationException e) {
            throw new SqlExecException("createIndex not supported by " + engine.engineName(), e);
        } catch (java.io.IOException e) {
            throw new SqlExecException("create index failed: " + table, e);
        }
        return QueryResult.ok(0, "CREATE INDEX " + stmt.indexName() + " ON " + table);
    }

    /** DROP INDEX（P28 当前库限定）。 */
    private QueryResult executeDropIndex(DropIndexStmt stmt) {
        String table = qualify(stmt.table());
        requireSchema(table);
        try {
            engine.dropIndex(table, stmt.indexName());
        } catch (UnsupportedOperationException e) {
            throw new SqlExecException("dropIndex not supported by " + engine.engineName(), e);
        } catch (java.io.IOException e) {
            throw new SqlExecException("drop index failed: " + table, e);
        }
        return QueryResult.ok(0, "DROP INDEX " + stmt.indexName() + " ON " + table);
    }

    /** 事务控制：BEGIN/COMMIT/ROLLBACK。引擎须实现 {@link TransactionalEngine}。 */
    private QueryResult executeTransaction(TransactionStmt stmt) {
        TransactionalEngine te = txEngine();
        if (te == null) {
            throw new SqlExecException("transaction statement requires a transactional engine, got: " + engine.engineName());
        }
        try {
            switch (stmt.action()) {
                case BEGIN:
                    te.begin();
                    return QueryResult.ok(0, "BEGIN");
                case COMMIT:
                    te.commit();
                    return QueryResult.ok(0, "COMMIT");
                case ROLLBACK:
                    te.rollback();
                    return QueryResult.ok(0, "ROLLBACK");
                default:
                    throw new SqlExecException("unsupported transaction action: " + stmt.action());
            }
        } catch (java.io.IOException e) {
            throw new SqlExecException("transaction " + stmt.action() + " failed", e);
        } catch (IllegalStateException e) {
            throw new SqlExecException(e.getMessage(), e);
        } catch (CommitConflictException e) {
            throw new SqlExecException(e.getMessage(), e);
        }
    }

    /** CREATE/DROP SEQUENCE（P23）。 */
    private QueryResult executeSequence(SequenceStmt stmt) {
        if (stmt.action() == SequenceStmt.Action.DROP) {
            sequenceManager.drop(stmt.name());
            return QueryResult.ok(0, "DROP SEQUENCE " + stmt.name());
        }
        long start = stmt.start() != null ? stmt.start() : 1;
        long increment = stmt.increment() != null ? stmt.increment() : 1;
        long min = stmt.minValue() != null ? stmt.minValue() : 1;
        long max = stmt.maxValue() != null ? stmt.maxValue() : Long.MAX_VALUE;
        if (increment == 0) {
            throw new SqlExecException("sequence increment cannot be 0");
        }
        if (min > max) {
            throw new SqlExecException("sequence MINVALUE " + min + " exceeds MAXVALUE " + max);
        }
        if (start < min || start > max) {
            throw new SqlExecException("sequence START " + start + " out of range [" + min + ", " + max + "]");
        }
        sequenceManager.create(stmt.name(), start, increment, min, max, stmt.cycle());
        return QueryResult.ok(0, "CREATE SEQUENCE " + stmt.name());
    }

    /**
     * P26 事件调度语句（CREATE/DROP/ALTER EVENT）。
     * <p>
     * CREATE：事件体须可解析（注册时校验语法），随后注册并按周期调度；DROP：取消调度并删除
     * 定义；ALTER：ENABLE 从此刻起重新调度 / DISABLE 取消调度。事件定义持久化于引擎数据目录
     * events.bin（{@code engine.dataDirectory()}），重启后恢复并继续调度。
     */
    private QueryResult executeEvent(EventStmt stmt) {
        switch (stmt.action()) {
            case CREATE:
                Parser.parse(stmt.body()); // 校验事件体可解析（执行失败另有 runSafe 兜底）
                eventScheduler.create(stmt);
                return QueryResult.ok(0, "CREATE EVENT " + stmt.name());
            case DROP:
                eventScheduler.drop(stmt.name());
                return QueryResult.ok(0, "DROP EVENT " + stmt.name());
            case ALTER:
                eventScheduler.alter(stmt.name(), stmt.enabled());
                return QueryResult.ok(0, "ALTER EVENT " + stmt.name()
                        + (stmt.enabled() ? " ENABLE" : " DISABLE"));
            default:
                throw new SqlExecException("unsupported event action: " + stmt.action());
        }
    }

    /** 关闭事件调度线程（服务端/Shell 关闭时调用，防线程泄漏）。 */
    public void close() {
        eventScheduler.close();
    }

    // ==================== SELECT ====================

    private QueryResult executeSelect(SelectStmt stmt) {
        return executeSelectWithCtes(stmt, null);
    }

    /** P31 WITH [RECURSIVE]：按声明顺序物化各 CTE（递归走不动点迭代），再执行最终 SELECT。 */
    private QueryResult executeWith(WithStmt stmt) {
        Map<String, CteTable> ctes = new HashMap<>();
        SelectExecutor sel = new SelectExecutor() {
            @Override
            public QueryResult execute(SelectStmt s) {
                return executeSelectWithCtes(s, ctes);
            }
        };
        for (WithStmt.Cte cte : stmt.ctes()) {
            if (cte.isRecursive()) {
                new RecursiveCteOp(cte, ctes, sel).run();
            } else {
                QueryResult r = executeSelectWithCtes(cte.anchor(), ctes);
                ctes.put(cte.name(), new CteTable(cte.name(), r.columns(), r.types(), r.rows()));
            }
        }
        return executeSelectWithCtes(stmt.select(), ctes);
    }

    /** F2 顶层 UNION [ALL]：分别执行左右分支 → 列数校验 → 拼接（ALL 保留重复；UNION 按二进制去重）。 */
    private QueryResult executeUnion(UnionStmt u) {
        QueryResult l = executeSetTerm(u.left());
        QueryResult r = executeSetTerm(u.right());
        if (l.columns().size() != r.columns().size()) {
            throw new SqlExecException("the used SELECT statements have a different number of columns");
        }
        List<Object[]> rows = new ArrayList<>(l.rows());
        rows.addAll(r.rows());
        if (!u.all()) {
            Collation[] cols = new Collation[l.columns().size()];
            Arrays.fill(cols, Collations.binary(CharsetCodec.DEFAULT_CHARSET));
            rows = distinct(rows, cols);
        }
        return QueryResult.query(l.columns(), l.types(), rows);
    }

    /** 集合运算操作数：SELECT 或（链式）UNION。 */
    private QueryResult executeSetTerm(Statement s) {
        if (s instanceof UnionStmt) {
            return executeUnion((UnionStmt) s);
        }
        return executeSelect((SelectStmt) s);
    }

    /** P31：SELECT 执行（支持 CTE 表名解析与窗口函数改写）；P21 视图内联为 CTE。 */
    public QueryResult executeSelectWithCtes(SelectStmt stmt, Map<String, CteTable> ctes) {
        // P21 视图内联：本 SELECT 引用到的视图（传递闭包）物化为 CTE（普通视图重执行、物化视图读存储行）
        ctes = viewManager.inlineViews(stmt, ctes, this);
        // P13 读权限：每表可读列集合（别名 + 物理表名双键），供星号裁剪与显式列校验
        Map<String, Set<String>> readable = new HashMap<>();
        Map<String, String> aliasToTable = new HashMap<>();
        String singleTable = stmt.tables().isEmpty() || stmt.isJoinQuery()
                ? null : stmt.tables().get(0).table();
        for (SelectStmt.TableSource src : stmt.tables()) {
            registerReadable(src.table(), src.effectiveName(), readable, aliasToTable);
        }
        for (SelectStmt.Join j : stmt.joins()) {
            registerReadable(j.table(), j.alias() == null ? j.table() : j.alias(), readable, aliasToTable);
        }

        // P31：CTE 名 → Schema（供优化器解析 FROM 中的 CTE 表）
        Map<String, Schema> cteSchemas = null;
        if (ctes != null && !ctes.isEmpty()) {
            cteSchemas = new HashMap<>();
            for (Map.Entry<String, CteTable> e : ctes.entrySet()) {
                cteSchemas.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue().toSchema());
            }
        }

        // F2 派生表物化：FROM/JOIN 里的 (SELECT ...) 先执行 → 注册为别名 CTE（复用 CteTable/CteScanOp），
        // 供优化器/扫描算子按别名解析。派生表别名按当前库限定名回退到本地名（Planner/toScanOp 兜底）。
        boolean hasDerived = false;
        for (SelectStmt.TableSource src : stmt.tables()) {
            if (src.isSubquery()) {
                hasDerived = true;
                break;
            }
        }
        if (!hasDerived) {
            for (SelectStmt.Join j : stmt.joins()) {
                if (j.isSubquery()) {
                    hasDerived = true;
                    break;
                }
            }
        }
        if (hasDerived) {
            if (ctes == null) {
                ctes = new HashMap<>();
            }
            if (cteSchemas == null) {
                cteSchemas = new HashMap<>();
            }
            for (SelectStmt.TableSource src : stmt.tables()) {
                if (src.isSubquery()) {
                    materializeDerived(src.subquery(), src.alias(), ctes, cteSchemas);
                }
            }
            for (SelectStmt.Join j : stmt.joins()) {
                if (j.isSubquery()) {
                    materializeDerived(j.subquery(), j.alias(), ctes, cteSchemas);
                }
            }
        }

        // P31：窗口函数收集/改写（投影 + ORDER BY），禁 WHERE 内窗口函数
        List<Expression> rawExprs = new ArrayList<>();
        for (SelectStmt.SelectItem it : stmt.items()) {
            rawExprs.add(it.expr());
        }
        WindowPlan wp = new WindowPlan();
        boolean hasWindow = wp.validateAndRewrite(rawExprs, stmt.orderBy());
        if (stmt.where() != null && WindowPlan.containsWindow(stmt.where())) {
            throw new SqlExecException("window functions are not allowed in the WHERE clause");
        }
        if (stmt.having() != null && WindowPlan.containsWindow(stmt.having())) {
            throw new SqlExecException("window functions are not allowed in the HAVING clause");
        }
        // 改写（注册 __winN 调用）必须先于 WindowOp 构造——calls 列表在 rewrite 期间填充
        List<Expression> rewrittenExprs = wp.rewrite(rawExprs);
        List<SelectStmt.OrderItem> rewrittenOrder = wp.rewriteOrder(stmt.orderBy());

        // P17：优化器（重排序 / 连接策略 / 谓词下推 / 点查）→ 计划 → 算子
        // B5-1 #30：显式事务中禁用二级索引访问路径（row_disk 二级索引不经 overlay，防 read-your-writes 失真）
        Operator source = toOperator(new Planner(engine, cteSchemas, currentSession().currentDatabase(),
                infoSchema, allowSecondaryIndex()).plan(stmt), ctes);

        TupleSchema baseSchema = source.schema();
        if (hasWindow) {
            source = new WindowOp(source, wp.calls());
        }

        List<SelectStmt.SelectItem> items = new ArrayList<>(rawExprs.size());
        for (int i = 0; i < rewrittenExprs.size(); i++) {
            items.add(new SelectStmt.SelectItem(rewrittenExprs.get(i), stmt.items().get(i).alias()));
        }
        List<Projection.Item> projection = buildProjection(items, baseSchema, readable);
        if (hasWindow) {
            projection = patchWindowTypes(projection, wp.calls(), baseSchema);
        }

        // P13 显式列引用读权限（无权列明确拒绝；聚合/窗口函数参数内列引用一并校验）
        for (Projection.Item it : projection) {
            checkColumnReads(it.expr, readable, aliasToTable, singleTable);
        }
        if (hasWindow) {
            for (WindowCallExpr wc : wp.calls()) {
                for (Expression a : wc.args()) {
                    checkColumnReads(a, readable, aliasToTable, singleTable);
                }
                for (Expression p : wc.spec().partitionBy()) {
                    checkColumnReads(p, readable, aliasToTable, singleTable);
                }
                for (SelectStmt.OrderItem o : wc.spec().orderBy()) {
                    checkColumnReads(o.expr(), readable, aliasToTable, singleTable);
                }
            }
        }
        // #38 F1：HAVING 列读权限一并校验（分组后过滤，同 WHERE 语义）
        if (stmt.having() != null) {
            checkColumnReads(stmt.having(), readable, aliasToTable, singleTable);
        }

        if (isAggregateQuery(projection) || stmt.hasGroupBy() || stmt.having() != null) {
            return executeAggregate(source, projection, stmt, baseSchema);
        }

        Map<String, Expression> aliases = aliasMap(projection);
        if (!stmt.orderBy().isEmpty()) {
            // #32 P4：前向分页/行偏移时只排输出序前 K 行（有界堆部分排序），替代全量排序
            source = new OrderByOp(source, rewrittenOrder, aliases, orderByTopN(stmt));
        }
        source = new ProjectOp(source, projection);

        source.open();
        // P2 分页内存优化：非 DISTINCT 且带 SIZE 分页时只保留目标窗口，不物化全量行
        List<Object[]> rows = collectRows(source, stmt.page(), stmt.size(), stmt.offset(), stmt.distinct());
        source.close();

        // P13 列脱敏：投影阶段替换有掩码列返回值（聚合查询不掩码）
        rows = applyMasks(projection, aliasToTable, singleTable, rows);

        if (stmt.distinct()) {
            rows = distinct(rows, projectionCollations(projection));
        }
        rows = paginate(rows, stmt.page(), stmt.size(), stmt.offset());
        return QueryResult.query(names(projection), types(projection), rows);
    }

    /** F2 派生表物化：执行子查询 → 以别名注册 CteTable + Schema（后续扫描按别名读取物化行）。 */
    private void materializeDerived(SelectStmt sub, String alias, Map<String, CteTable> ctes,
                                    Map<String, Schema> cteSchemas) {
        String key = alias.toLowerCase(Locale.ROOT);
        QueryResult r = executeSelectWithCtes(sub, ctes);
        CteTable ct = new CteTable(key, r.columns(), r.types(), r.rows());
        ctes.put(key, ct);
        cteSchemas.put(key, ct.toSchema());
    }

    /** P13：递归校验投影表达式内的列引用读权限（含聚合函数参数）。 */
    private void checkColumnReads(Expression e, Map<String, Set<String>> readable,
                                  Map<String, String> aliasToTable, String singleTable) {
        if (e instanceof ColumnRefExpr) {
            ColumnRefExpr ref = (ColumnRefExpr) e;
            String table = ref.table() != null
                    ? aliasToTable.get(ref.table().toLowerCase(Locale.ROOT)) : singleTable;
            if (table != null) {
                Set<String> allowed = readable.get(table.toLowerCase(Locale.ROOT));
                if (allowed != null && !allowed.contains(ref.column().toLowerCase(Locale.ROOT))) {
                    throw new SqlExecException("permission denied for column '" + ref.column() + "'");
                }
            }
            return;
        }
        if (e instanceof FuncCallExpr) {
            for (Expression arg : ((FuncCallExpr) e).args()) {
                checkColumnReads(arg, readable, aliasToTable, singleTable);
            }
            return;
        }
        if (e instanceof WindowCallExpr) {
            WindowCallExpr w = (WindowCallExpr) e;
            for (Expression arg : w.args()) {
                checkColumnReads(arg, readable, aliasToTable, singleTable);
            }
            for (Expression p : w.spec().partitionBy()) {
                checkColumnReads(p, readable, aliasToTable, singleTable);
            }
            for (SelectStmt.OrderItem o : w.spec().orderBy()) {
                checkColumnReads(o.expr(), readable, aliasToTable, singleTable);
            }
            return;
        }
        // F2：BETWEEN / IS / IN（值表）/ CASE 递归校验；子查询（IN/EXISTS）列在各自作用域内已校验
        if (e instanceof BetweenExpr) {
            BetweenExpr b = (BetweenExpr) e;
            checkColumnReads(b.value(), readable, aliasToTable, singleTable);
            checkColumnReads(b.low(), readable, aliasToTable, singleTable);
            checkColumnReads(b.high(), readable, aliasToTable, singleTable);
            return;
        }
        if (e instanceof IsExpr) {
            checkColumnReads(((IsExpr) e).operand(), readable, aliasToTable, singleTable);
            return;
        }
        if (e instanceof InExpr) {
            InExpr in = (InExpr) e;
            checkColumnReads(in.value(), readable, aliasToTable, singleTable);
            for (Expression item : in.list()) {
                checkColumnReads(item, readable, aliasToTable, singleTable);
            }
            return;
        }
        if (e instanceof CaseExpr) {
            CaseExpr c = (CaseExpr) e;
            if (c.base() != null) {
                checkColumnReads(c.base(), readable, aliasToTable, singleTable);
            }
            for (CaseExpr.When w : c.whens()) {
                checkColumnReads(w.when(), readable, aliasToTable, singleTable);
                checkColumnReads(w.then(), readable, aliasToTable, singleTable);
            }
            if (c.elseExpr() != null) {
                checkColumnReads(c.elseExpr(), readable, aliasToTable, singleTable);
            }
        }
    }

    /** P13：登记表读权限（可读列集合，null = 全部列），按别名与物理表名双键。 */
    private void registerReadable(String table, String alias, Map<String, Set<String>> readable,
                                  Map<String, String> aliasToTable) {
        Set<String> allowed = accessController.readableColumns(currentSession(), table);
        String a = alias.toLowerCase(Locale.ROOT);
        readable.put(a, allowed);
        aliasToTable.put(a, table);
        readable.put(table.toLowerCase(Locale.ROOT), allowed);
    }

    /**
     * 聚合查询：无 GROUP BY 输出单行（既有 P8）；有 GROUP BY 按 {@code stmt.groupBy()} 分组、
     * {@code stmt.having()} 过滤（#38 F1），输出每组一行。ORDER BY 把排序键映射到输出列
     * （别名/列名）后对分组结果排序；分页/去重与普通查询一致。
     */
    private QueryResult executeAggregate(Operator source, List<Projection.Item> projection,
                                         SelectStmt stmt, TupleSchema baseSchema) {
        Operator agg = new AggregateOp(source, projection, stmt.groupBy(), stmt.having());
        Operator op = agg;
        if (!stmt.orderBy().isEmpty()) {
            // 分组结果按输出列排序：ORDER BY 引用投影别名/输出列名（聚合表达式原样保留，
            // 无法映射到输出列时由求值器报错）
            List<SelectStmt.OrderItem> groupOrder = mapGroupOrder(stmt, projection);
            op = new OrderByOp(op, groupOrder, Collections.<String, Expression>emptyMap(), 0);
        }
        op.open();
        List<Object[]> rows = collectRows(op, stmt.page(), stmt.size(), stmt.offset(), stmt.distinct());
        op.close();
        // #3 正确性：与普通查询路径一致——DISTINCT 需全量去重、分页需在窗口内重新切片。
        // 修复前聚合查询丢弃这两步：GROUP BY + PAGE>0/LIMIT OFFSET 返回整个窗口、DISTINCT 聚合被忽略。
        if (stmt.distinct()) {
            rows = distinct(rows, projectionCollations(projection));
        }
        rows = paginate(rows, stmt.page(), stmt.size(), stmt.offset());
        return QueryResult.query(names(projection), types(projection), rows);
    }

    /** #38 F1：把 GROUP BY 查询的 ORDER BY 项映射为输出列引用（别名/列名匹配；未匹配原样保留）。 */
    private static List<SelectStmt.OrderItem> mapGroupOrder(SelectStmt stmt, List<Projection.Item> projection) {
        List<SelectStmt.OrderItem> out = new ArrayList<>(stmt.orderBy().size());
        for (SelectStmt.OrderItem o : stmt.orderBy()) {
            Expression mapped = mapGroupOrderExpr(o.expr(), projection);
            out.add(new SelectStmt.OrderItem(mapped, o.desc()));
        }
        return out;
    }

    private static Expression mapGroupOrderExpr(Expression e, List<Projection.Item> projection) {
        if (e instanceof ColumnRefExpr) {
            ColumnRefExpr ref = (ColumnRefExpr) e;
            for (Projection.Item it : projection) {
                if (it.name != null && it.name.equalsIgnoreCase(ref.column())) {
                    return new ColumnRefExpr(null, it.name);
                }
            }
        }
        return e; // 未映射（如 ORDER BY COUNT(*)）：保留原表达式，求值时按输出元组解析
    }

    /**
     * 把优化器计划翻译为算子（P17）：Scan → 点查/全表扫描 + 下推过滤；连接节点按策略
     * 选 Index NLJ / Hash（build 侧可配）/ Nested Loop；FilterNode → 残留过滤。
     * P31：SingleRowNode → 单行算子；CTE 表名命中 ctes → CteScanOp。
     */
    private Operator toOperator(PlanNode node, Map<String, CteTable> ctes) {
        if (node instanceof PlanNode.SingleRowNode) {
            return new SingleRowOp();
        }
        if (node instanceof PlanNode.ScanNode) {
            PlanNode.ScanNode s = (PlanNode.ScanNode) node;
            Operator op = toScanOp(s, ctes);
            for (Expression f : s.filters()) {
                op = new FilterOp(op, f);
            }
            // P13 RLS：行级策略谓词 AND 进扫描（单表/连接均在 Scan 级注入，与 MVCC 快照一致）
            for (Expression rls : accessController.rlsPredicates(currentSession(), s.table())) {
                op = new FilterOp(op, rls);
            }
            return op;
        }
        if (node instanceof PlanNode.HashJoinNode) {
            PlanNode.HashJoinNode h = (PlanNode.HashJoinNode) node;
            Operator left = toOperator(h.left(), ctes);
            Operator right = toOperator(h.right(), ctes);
            HashJoinOp hj = HashJoinOp.tryCreate(left, right, h.on(), h.buildLeft());
            return hj != null ? hj : new NestedLoopJoinOp(left, right, h.on());
        }
        if (node instanceof PlanNode.IndexNestedLoopJoinNode) {
            PlanNode.IndexNestedLoopJoinNode n = (PlanNode.IndexNestedLoopJoinNode) node;
            Operator outer = toOperator(n.left(), ctes);
            // B5-1 #30：innerIndexName 非 null = 二级索引探针（可多行）；内表下推过滤随右节点传入
            return new IndexNestedLoopJoinOp(outer, engine, n.innerTable(), n.innerAlias(),
                    n.innerSchema(), n.innerKeyColumn(), n.innerIndexName(),
                    n.innerFilters(), n.on());
        }
        if (node instanceof PlanNode.NestedLoopJoinNode) {
            PlanNode.NestedLoopJoinNode n = (PlanNode.NestedLoopJoinNode) node;
            Operator left = toOperator(n.left(), ctes);
            Operator right = toOperator(n.right(), ctes);
            return new NestedLoopJoinOp(left, right, n.on());
        }
        if (node instanceof PlanNode.FilterNode) {
            PlanNode.FilterNode f = (PlanNode.FilterNode) node;
            return new FilterOp(toOperator(f.child(), ctes), f.predicate());
        }
        throw new SqlExecException("unsupported plan node: " + node.getClass().getSimpleName());
    }

    /** 表扫描：CTE/派生表名命中 → CteScanOp；information_schema → 虚拟表扫描；否则引擎 ScanOp。 */
    private Operator toScanOp(PlanNode.ScanNode s, Map<String, CteTable> ctes) {
        if (ctes != null) {
            CteTable ct = ctes.get(s.table().toLowerCase(Locale.ROOT));
            // F2 派生表：别名被 qualify 成 db. 前缀时回退本地名
            if (ct == null && NameUtil.hasDb(s.table())) {
                ct = ctes.get(NameUtil.localName(s.table()).toLowerCase(Locale.ROOT));
            }
            if (ct != null) {
                return new CteScanOp(ct, s.alias());
            }
        }
        String db = NameUtil.dbOf(s.table());
        if (db != null && db.equalsIgnoreCase(InfoSchema.DB)) {
            return new InfoSchemaScanOp(infoSchema, NameUtil.localName(s.table()), s.alias(), s.schema());
        }
        // B5-1 #30：二级索引点查（indexAccess 非 null）——等值区间扫描 + 回表
        return new ScanOp(engine, s.table(), s.alias(), s.schema(), s.pointKey(), s.indexAccess());
    }

    /** EXPLAIN SELECT：优化器生成计划 → 计划树文本（每行一行，列名 plan）。 */
    private QueryResult executeExplain(ExplainStmt stmt) {
        String text = PlanPrinter.format(new Planner(engine, null, currentSession().currentDatabase(),
                infoSchema, allowSecondaryIndex()).plan(stmt.select()));
        List<Object[]> rows = new ArrayList<>();
        for (String line : text.split("\n")) {
            rows.add(new Object[]{line});
        }
        return QueryResult.query(Collections.singletonList("plan"),
                Collections.singletonList("VARCHAR"), rows);
    }

    // ==================== P20 备份 / 恢复 / 闪回 / binlog 清理 ====================

    private QueryResult executeBackup(BackupStmt stmt) {
        // #4 安全：备份读出全部数据，须认证
        accessController.requireAuth(currentSession());
        try {
            if (stmt.incremental()) {
                BinlogManager binlog = requireBinlog();
                Path dir = Paths.get(stmt.dir());
                // 从备份目录已覆盖位点接续；先取水位再读窗口（冻结写路径保证一致）
                long from;
                synchronized (engine) {
                    from = IncrementalBackup.lastCoveredPosition(dir);
                }
                IncrementalBackup.Result r = IncrementalBackup.backup(binlog, dir, from);
                return QueryResult.ok(0, "incremental backup done: " + r.from + ".." + r.to);
            }
            FullBackup.Result r = FullBackup.backup(engine, Paths.get(stmt.dir()));
            return QueryResult.ok(0, "full backup done at position " + r.position);
        } catch (IOException e) {
            throw new SqlExecException("backup failed: " + e.getMessage(), e);
        }
    }

    private QueryResult executeRestore(RestoreStmt stmt) {
        // #4 安全：恢复覆盖目标库，须认证
        accessController.requireAuth(currentSession());
        try {
            Restore.restore(Paths.get(stmt.targetDir()), Paths.get(stmt.backupDir()),
                    engineOpener, stmt.targetLsn(), stmt.targetTs());
            return QueryResult.ok(0, "restore done into " + stmt.targetDir());
        } catch (IOException e) {
            throw new SqlExecException("restore failed: " + e.getMessage(), e);
        }
    }

    private QueryResult executeFlashback(FlashbackStmt stmt) {
        // #4 安全：闪回改写表数据，须认证
        accessController.requireAuth(currentSession());
        requireSchema(stmt.table());
        try {
            int n = Flashback.flashbackTable(engine, requireBinlog(), stmt.table(),
                    stmt.fromLsn(), stmt.fromTs());
            return QueryResult.ok(0, "flashback " + stmt.table() + ": compensated " + n + " record(s)");
        } catch (IOException e) {
            throw new SqlExecException("flashback failed: " + e.getMessage(), e);
        }
    }

    private QueryResult executePurgeBinlog(PurgeBinlogStmt stmt) {
        // #4 安全：清理 binlog 属特权维护操作，须认证
        accessController.requireAuth(currentSession());
        BinlogManager binlog = requireBinlog();
        try {
            int n;
            if (stmt.byTime()) {
                n = BinlogPurger.purgeOlderThan(binlog, stmt.cutoffTs(), 0, 0);
            } else {
                n = BinlogPurger.purge(binlog, new BinlogPurger.Policy(stmt.minRetainLsn(), 0, 0));
            }
            return QueryResult.ok(0, "purged " + n + " binlog segment(s)");
        } catch (IOException e) {
            throw new SqlExecException("purge binlog failed: " + e.getMessage(), e);
        }
    }

    private BinlogManager requireBinlog() {
        BinlogManager binlog = engine.binlogManager();
        if (binlog == null) {
            throw new SqlExecException("engine " + engine.engineName() + " has no binlog");
        }
        return binlog;
    }

    // ==================== P13 认证 / 授权 / RLS / 脱敏 ====================

    private QueryResult executeLogin(LoginStmt stmt) {
        accessController.login(currentSession(), stmt.userName(), stmt.password());
        return QueryResult.ok(0, "login ok: " + stmt.userName());
    }

    private QueryResult executeLogout(LogoutStmt stmt) {
        accessController.logout(currentSession());
        return QueryResult.ok(0, "logout ok");
    }

    /** 账户管理：CREATE/DROP USER/ROLE（需登录；引导期无用户时匿名可建首个用户）。 */
    private QueryResult executeAccount(AccountStmt stmt) {
        accessController.requireAuth(currentSession());
        switch (stmt.op()) {
            case CREATE_USER:
                accessController.users().createUser(stmt.name(), stmt.host(),
                        accessController.authenticator().hash(stmt.password() == null ? "" : stmt.password()),
                        true);
                return QueryResult.ok(0, "CREATE USER '" + stmt.name() + "'");
            case DROP_USER:
                accessController.users().dropUser(stmt.name());
                return QueryResult.ok(0, "DROP USER '" + stmt.name() + "'");
            case CREATE_ROLE:
                accessController.users().createRole(stmt.name());
                return QueryResult.ok(0, "CREATE ROLE '" + stmt.name() + "'");
            default:
                accessController.users().dropRole(stmt.name());
                return QueryResult.ok(0, "DROP ROLE '" + stmt.name() + "'");
        }
    }

    /** GRANT/REVOKE：对象权限授予/撤销角色，或角色授予/撤销用户。 */
    private QueryResult executeGrant(GrantStmt stmt) {
        accessController.requireAuth(currentSession());
        if (stmt.kind() == GrantStmt.Kind.PRIVILEGE) {
            for (Privilege p : stmt.privileges()) {
                if (stmt.revoke()) {
                    accessController.users().revokePrivilege(stmt.roleName(), p);
                } else {
                    accessController.users().grantPrivilege(stmt.roleName(), p);
                }
            }
        } else {
            if (stmt.revoke()) {
                accessController.users().revokeRoleFromUser(stmt.roleName(), stmt.userName());
            } else {
                accessController.users().grantRoleToUser(stmt.roleName(), stmt.userName());
            }
        }
        return QueryResult.ok(0, (stmt.revoke() ? "REVOKE " : "GRANT ") + stmt.toString().substring(
                stmt.revoke() ? "REVOKE ".length() : "GRANT ".length()));
    }

    /** CREATE/DROP POLICY：RLS 策略（创建时校验谓词可解析）。 */
    private QueryResult executePolicy(PolicyStmt stmt) {
        accessController.requireAuth(currentSession());
        if (stmt.drop()) {
            accessController.users().dropPolicy(stmt.table());
        } else {
            try {
                Parser.parseExpression(stmt.predicate());
            } catch (RuntimeException e) {
                throw new SqlExecException("invalid policy predicate: " + e.getMessage(), e);
            }
            accessController.users().createPolicy(stmt.table(), stmt.predicate(), stmt.roles());
        }
        return QueryResult.ok(0, (stmt.drop() ? "DROP POLICY" : "CREATE POLICY") + " ON " + stmt.table());
    }

    /** CREATE/DROP MASK：列脱敏规则。 */
    private QueryResult executeMask(MaskStmt stmt) {
        accessController.requireAuth(currentSession());
        if (stmt.drop()) {
            accessController.users().dropMask(stmt.table(), stmt.column());
        } else {
            accessController.users().createMask(stmt.table(), stmt.column(), stmt.type());
        }
        return QueryResult.ok(0, (stmt.drop() ? "DROP MASK" : "CREATE MASK") + " ON "
                + stmt.table() + "(" + stmt.column() + ")");
    }

    // ==================== INSERT / UPDATE / DELETE / CREATE TABLE ====================

    private QueryResult executeInsert(InsertStmt stmt) {
        // P28 当前库限定（视图为根库对象：限定名查不到视图 → 直接走底层表）
        String table = qualify(stmt.table());
        // P21 视图：可更新单表视图 INSERT 重写到底层表
        View view = viewTarget(table);
        if (view != null) {
            return executeInsert(rewriteViewInsert(stmt, view));
        }
        accessController.checkAction(currentSession(), Privilege.Action.INSERT, table);
        Schema s = requireSchema(table);
        int n = s.columnCount();
        if (!s.hasPrimaryKey()) {
            throw new SqlExecException("table has no primary key: " + table);
        }
        int[] colIndexes = insertColumnIndexes(stmt, s);
        int pkIdx = s.primaryKeyIndex();
        // P23 自增列：隐式序列分配 NULL/缺省值；显式值抬升水位
        String autoCol = sequenceManager.autoColumn(table);
        int autoIdx = -1;
        if (autoCol != null) {
            autoIdx = s.indexOf(autoCol);
            if (autoIdx < 0) {
                autoCol = null; // 自增列已不存在（异常状态）：退化普通插入
                autoIdx = -1;
            }
        }
        // 语句级事务：多行 INSERT 原子性——任一行失败（重复键/约束）整条回滚，对齐 MySQL。
        // 已在显式事务中则不嵌套，错误交给外层事务决定。
        boolean autoTxn = beginIfApplicable();
        long affected = 0;
        Long firstAuto = null;
        try {
            for (List<Expression> rowExprs : stmt.rows()) {
                if (rowExprs.size() != colIndexes.length) {
                    throw new SqlExecException("value count " + rowExprs.size()
                            + " does not match column count " + colIndexes.length);
                }
                byte[][] vals = new byte[n][];
                for (int i = 0; i < colIndexes.length; i++) {
                    int idx = colIndexes[i];
                    Object v = ExprEvaluator.eval(rowExprs.get(i), Tuple.EMPTY);
                    if (idx == autoIdx) {
                        if (v == null) {
                            continue; // 缺省/NULL → 行尾自动分配
                        }
                        if (v instanceof Number) {
                            sequenceManager.noteExplicitValue(table, ((Number) v).longValue());
                        }
                    }
                    vals[idx] = encodeColumn(s.column(idx), v);
                }
                // 自增列缺省/NULL：分配下一个值（LAST_INSERT_ID = 本语句首个自动值）
                if (autoIdx >= 0 && vals[autoIdx] == null) {
                    long av = sequenceManager.nextValue(table);
                    vals[autoIdx] = encodeColumn(s.column(autoIdx), av);
                    if (firstAuto == null) {
                        firstAuto = av;
                    }
                }
                // P21 触发器 BEFORE INSERT：NEW 可改（含主键/自增列），回写后用于实际插入
                vals = fireBefore(table, TriggerStmt.Event.INSERT, vals, null);
                checkNotNull(s, vals);
                // P26 约束：UNIQUE 重复 + 外键父行存在（语句级事务内执行，失败整体回滚）
                constraints.checkInsert(s, vals);
                byte[] pkBytes = vals[pkIdx];
                if (pkBytes == null) {
                    throw new SqlExecException("primary key column '" + s.column(pkIdx).name() + "' cannot be null");
                }
                try {
                    engine.insert(table, new Row(new PK(pkBytes), vals));
                } catch (java.io.IOException ex) {
                    throw new SqlExecException("insert failed: " + table, ex);
                } catch (IllegalArgumentException ex) {
                    // 裸引擎错误（主键/唯一冲突等）→ 规范 SQL 错误码
                    throw dmlError("insert", ex);
                }
                // P21 触发器 AFTER INSERT：NEW 为已插入行（只读）
                fireAfter(table, TriggerStmt.Event.INSERT, vals, null);
                affected++;
            }
        } catch (RuntimeException e) {
            if (autoTxn) {
                rollbackQuietly();
            } else {
                rollbackStatement(); // #25 B3：显式事务内仅回滚本语句改动
            }
            throw e;
        }
        if (autoTxn) {
            commitIfApplicable();
        }
        if (firstAuto != null) {
            ExecContext ctx = ExecContext.current();
            if (ctx != null) {
                ctx.setLastInsertId(firstAuto);
            }
        }
        return QueryResult.ok(affected, "INSERT INTO " + table + ": " + affected + " row(s) affected");
    }

    /** 若引擎支持事务且当前不在事务中，开启语句级事务，返回是否开启。 */
    private boolean beginIfApplicable() {
        TransactionalEngine te = txEngine();
        if (te != null && !te.inTransaction()) {
            try {
                te.begin();
                return true;
            } catch (java.io.IOException e) {
                throw new SqlExecException("cannot begin transaction for insert", e);
            }
        }
        return false;
    }

    /** 提交语句级事务。 */
    private void commitIfApplicable() {
        TransactionalEngine te = txEngine();
        if (te != null) {
            try {
                te.commit();
            } catch (java.io.IOException | IllegalStateException | CommitConflictException e) {
                throw new SqlExecException("commit failed: " + e.getMessage(), e);
            }
        }
    }

    /** 语句失败时尽力回滚语句级事务（不回滚外层事务）。 */
    private void rollbackQuietly() {
        TransactionalEngine te = txEngine();
        if (te != null) {
            try {
                te.rollback();
            } catch (java.io.IOException | IllegalStateException ignore) {
                // best-effort
            }
        }
    }

    /** #25 B3：显式事务内语句失败 → 仅撤销本语句的改动（事务保持活动，对齐 MySQL 语句级原子性）。 */
    private void rollbackStatement() {
        TransactionalEngine te = txEngine();
        if (te != null) {
            te.rollbackStatement();
        }
    }

    private int[] insertColumnIndexes(InsertStmt stmt, Schema s) {
        if (stmt.columns().isEmpty()) {
            int[] all = new int[s.columnCount()];
            for (int i = 0; i < all.length; i++) {
                all[i] = i;
            }
            return all;
        }
        int[] idx = new int[stmt.columns().size()];
        for (int i = 0; i < idx.length; i++) {
            int c = s.indexOf(stmt.columns().get(i));
            if (c < 0) {
                throw new SqlExecException("unknown column: " + stmt.columns().get(i) + " in " + stmt.table());
            }
            idx[i] = c;
        }
        return idx;
    }

    /**
     * B1-1 构造 DML 数据源算子：WHERE 为主键等值 → 主键点查 ScanOp（O(1)）；非主键列等值且该列
     * 有二级索引 → B5-1 #30 二级索引点查 ScanOp（索引区间扫描 + 回表）；否则全表扫描 + 过滤。
     * <p>
     * 复用 {@link Planner#detectPointKey}/{@link Planner#detectIndexKey} 的探测逻辑：命中时从合取里
     * 剔除产生点查的那个子句，其余合取（如其它 pk=const、非主键条件）仍作 FilterOp 谓词——保证
     * {@code WHERE pk=1 AND pk=2} 与 {@code WHERE pk=1 AND other=3} 语义不变。未命中点查时退回原全表扫描 + 过滤。
     * 显式事务中禁用二级索引（row_disk 二级索引不经 overlay，防 read-your-writes 失真）。
     */
    private Operator dmlSource(String table, Schema s, Expression where) {
        List<Expression> conjuncts = Rule.splitConjuncts(where);
        int[] pointIndex = new int[1];
        byte[] pk = Planner.detectPointKey(conjuncts, s, NameUtil.localName(table), pointIndex);
        PlanNode.IndexAccess ix = pk == null && allowSecondaryIndex()
                ? Planner.detectIndexKey(conjuncts, table, NameUtil.localName(table), s, pointIndex,
                        com.github.obhen233.engine.EngineCapability.of(engine))
                : null;
        if (pk != null || ix != null) {
            Operator scan = new ScanOp(engine, table, table, s, pk, ix);
            List<Expression> rest = new ArrayList<>();
            for (int i = 0; i < conjuncts.size(); i++) {
                if (i != pointIndex[0]) {
                    rest.add(conjuncts.get(i));
                }
            }
            if (rest.isEmpty()) {
                return scan;
            }
            return new FilterOp(scan, Planner.combineAnd(rest));
        }
        Operator scan = new ScanOp(engine, table, table, s, null);
        return where == null ? scan : new FilterOp(scan, where);
    }

    private QueryResult executeUpdate(UpdateStmt stmt) {
        // P28 当前库限定（视图为根库对象：限定名查不到视图 → 直接走底层表）
        String table = qualify(stmt.table());
        // P21 视图：可更新单表视图 UPDATE 重写到底层表
        View view = viewTarget(table);
        if (view != null) {
            return executeUpdate(rewriteViewUpdate(stmt, view));
        }
        accessController.checkAction(currentSession(), Privilege.Action.UPDATE, table);
        Schema s = requireSchema(table);
        // B1-1：WHERE 主键等值 → 点查 ScanOp（O(1)），避免全表扫描；否则全表 + 过滤
        Operator src = dmlSource(table, s, stmt.where());
        // P13 RLS：行级策略谓词限制可更新行集
        for (Expression rls : accessController.rlsPredicates(currentSession(), table)) {
            src = new FilterOp(src, rls);
        }
        // 语句级事务：多行 UPDATE 原子性——任一行失败（主键冲突/约束/主键变更删插间隙）
        // 整条回滚，对齐 MySQL。已在显式事务中则不嵌套。
        boolean autoTxn = beginIfApplicable();
        src.open();
        long affected = 0;
        try {
            Tuple t;
            while ((t = src.next()) != null) {
                Row oldRow = t.row();
                if (oldRow == null) {
                    throw new SqlExecException("update requires source row");
                }
                byte[][] vals = new byte[s.columnCount()][];
                for (int i = 0; i < vals.length; i++) {
                    vals[i] = oldRow.get(i); // 未赋值列保留原字节
                }
                for (UpdateStmt.Assignment a : stmt.assignments()) {
                    int idx = s.indexOf(a.column());
                    if (idx < 0) {
                        throw new SqlExecException("unknown column: " + a.column());
                    }
                    Object v = ExprEvaluator.eval(a.value(), t); // 对旧行求值
                    vals[idx] = encodeColumn(s.column(idx), v);
                }
                // P21 触发器 BEFORE UPDATE：NEW 可改（回写）、OLD 只读
                vals = fireBefore(table, TriggerStmt.Event.UPDATE, vals, rowBytes(oldRow, s.columnCount()));
                checkNotNull(s, vals);
                PK oldPk = oldRow.pk();
                // P26 约束：UNIQUE 重复（排除自身）+ 子行外键父行存在；父引用列变化触发 ON UPDATE 级联
                constraints.checkUpdate(s, vals, oldPk);
                constraints.checkParentUpdate(table, s, oldRow, vals);
                PK newPk = new PK(vals[s.primaryKeyIndex()]);
                Row newRow = new Row(newPk, vals);
                try {
                    if (newPk.equals(oldPk)) {
                        engine.update(table, oldPk, newRow);
                    } else {
                        // 主键变更：删旧插新
                        engine.delete(table, oldPk);
                        engine.insert(table, newRow);
                    }
                } catch (java.io.IOException ex) {
                    throw new SqlExecException("update failed: " + table, ex);
                } catch (IllegalArgumentException ex) {
                    // 裸引擎错误（no such key / 主键冲突）→ 规范 SQL 错误码
                    throw dmlError("update", ex);
                }
                // P21 触发器 AFTER UPDATE：NEW（更新后）/OLD 均只读
                fireAfter(table, TriggerStmt.Event.UPDATE, vals, rowBytes(oldRow, s.columnCount()));
                affected++;
            }
            src.close();
        } catch (RuntimeException e) {
            if (autoTxn) {
                rollbackQuietly();
            } else {
                rollbackStatement(); // #25 B3：显式事务内仅回滚本语句改动
            }
            throw e;
        }
        if (autoTxn) {
            commitIfApplicable();
        }
        return QueryResult.ok(affected, "UPDATE " + table + ": " + affected + " row(s) affected");
    }

    private QueryResult executeDelete(DeleteStmt stmt) {
        // P28 当前库限定（视图为根库对象：限定名查不到视图 → 直接走底层表）
        String table = qualify(stmt.table());
        // P21 视图：可更新单表视图 DELETE 重写到底层表
        View view = viewTarget(table);
        if (view != null) {
            return executeDelete(rewriteViewDelete(stmt, view));
        }
        accessController.checkAction(currentSession(), Privilege.Action.DELETE, table);
        Schema s = requireSchema(table);
        // B1-1：WHERE 主键等值 → 点查 ScanOp（O(1)），避免全表扫描；否则全表 + 过滤
        Operator src = dmlSource(table, s, stmt.where());
        // P13 RLS：行级策略谓词限制可删除行集
        for (Expression rls : accessController.rlsPredicates(currentSession(), table)) {
            src = new FilterOp(src, rls);
        }
        // 语句级事务：多行 DELETE 原子性——任一行失败（约束/级联）整条回滚，对齐 MySQL。
        // 已在显式事务中则不嵌套。
        boolean autoTxn = beginIfApplicable();
        src.open();
        long affected = 0;
        try {
            Tuple t;
            while ((t = src.next()) != null) {
                if (t.pk() == null) {
                    throw new SqlExecException("delete requires source row");
                }
                Row oldRow = t.row();
                // P26 约束：父行删除前触发 ON DELETE 动作（RESTRICT 拦截 / CASCADE 删子 / SET NULL）
                constraints.checkParentDelete(table, s, oldRow);
                // P21 触发器 BEFORE DELETE：OLD 只读（无 NEW）
                fireBefore(table, TriggerStmt.Event.DELETE, null, rowBytes(oldRow, s.columnCount()));
                try {
                    engine.delete(table, t.pk());
                } catch (java.io.IOException ex) {
                    throw new SqlExecException("delete failed: " + table, ex);
                } catch (IllegalArgumentException ex) {
                    // 裸引擎错误（no such key）→ 规范 SQL 错误码
                    throw dmlError("delete", ex);
                }
                // P21 触发器 AFTER DELETE：OLD 只读（无 NEW）
                fireAfter(table, TriggerStmt.Event.DELETE, null, rowBytes(oldRow, s.columnCount()));
                affected++;
            }
            src.close();
        } catch (RuntimeException e) {
            if (autoTxn) {
                rollbackQuietly();
            } else {
                rollbackStatement(); // #25 B3：显式事务内仅回滚本语句改动
            }
            throw e;
        }
        if (autoTxn) {
            commitIfApplicable();
        }
        return QueryResult.ok(affected, "DELETE FROM " + table + ": " + affected + " row(s) affected");
    }

    private QueryResult executeCreateTable(CreateTableStmt stmt) {
        // P28 当前库限定：Schema 表名带 db. 前缀 → 引擎路由到命名库子引擎
        String table = qualify(stmt.table());
        // P23：AUTO_INCREMENT 列 = 表隐式序列（校验：INT/BIGINT 且为主键列）
        String autoCol = autoIncrementColumn(stmt);
        if (autoCol != null) {
            validateAutoColumn(stmt, autoCol);
            sequenceManager.createImplicit(table, autoCol);
        }
        Schema schema = buildSchema(stmt, table);
        // P26 约束：外键被引用表/列存在且类型匹配（InnoDB 语义）
        constraints.validateCreateTable(schema);
        // P33：ENGINE= 必须经 SPI 注册（未注册引擎报错；mix 子引擎/单引擎一致性校验由引擎处理）
        if (stmt.engine() != null && !EngineRegistry.isRegistered(stmt.engine().toLowerCase(Locale.ROOT))) {
            throw new SqlExecException("unknown or unsupported engine: " + stmt.engine());
        }
        // P18：SHARD BY <col> SHARDS <n> —— 分片建表（仅 ShardedEngine 支持）
        if (stmt.sharded()) {
            if (!(unwrapRoot() instanceof ShardedEngine)) {
                throw new SqlExecException("SHARD BY requires a sharded engine");
            }
            if (stmt.shardCount() < 2) {
                throw new SqlExecException("SHARDS must be >= 2");
            }
            try {
                engine.createShardedTable(schema, stmt.shardBy(), stmt.shardCount());
            } catch (RuntimeException e) {
                if (autoCol != null) {
                    sequenceManager.dropImplicitIfExists(table);
                }
                throw e;
            }
            return QueryResult.ok(0, "CREATE TABLE " + schema.tableName());
        }
        try {
            // P24：带 ENGINE= 子句建表（mix 按表路由；单引擎校验与自身一致）
            // P34：通用表选项（RETENTION/DOWNSAMPLE）原样转发，引擎自行解释；无选项走 2 参版本
            Map<String, String> opts = stmt.options();
            if (opts == null || opts.isEmpty()) {
                engine.createTable(schema, stmt.engine());
            } else {
                engine.createTable(schema, stmt.engine(), opts);
            }
        } catch (RuntimeException e) {
            if (autoCol != null) {
                sequenceManager.dropImplicitIfExists(table); // 建表失败回滚隐式序列
            }
            throw e;
        }
        return QueryResult.ok(0, "CREATE TABLE " + schema.tableName());
    }

    /** P18：解包 MultiDbEngine 取根引擎（分片判定用）；未包装则原样返回。 */
    private StorageEngine unwrapRoot() {
        return engine instanceof MultiDbEngine ? ((MultiDbEngine) engine).rootEngine() : engine;
    }

    /** AUTO_INCREMENT 列（列定义里首个 autoIncrement 列；无则 null）。 */
    private static String autoIncrementColumn(CreateTableStmt stmt) {
        for (CreateTableStmt.ColumnDef c : stmt.columns()) {
            if (c.autoIncrement()) {
                return c.name();
            }
        }
        return null;
    }

    /** 校验建表自增列：须 INT/BIGINT 且为主键列（MySQL 语义：自增列必须是键）。 */
    private static void validateAutoColumn(CreateTableStmt stmt, String autoCol) {
        CreateTableStmt.ColumnDef def = null;
        for (CreateTableStmt.ColumnDef c : stmt.columns()) {
            if (c.name().equalsIgnoreCase(autoCol)) {
                def = c;
                break;
            }
        }
        if (def == null) {
            throw new SqlExecException("AUTO_INCREMENT column not found: " + autoCol);
        }
        if (def.type() != DataType.INT && def.type() != DataType.BIGINT) {
            throw new SqlExecException("AUTO_INCREMENT column must be INT or BIGINT: " + autoCol);
        }
        String pk = stmt.primaryKeyColumn();
        if (pk == null || !pk.equalsIgnoreCase(autoCol)) {
            throw new SqlExecException("AUTO_INCREMENT column must be the primary key: " + autoCol);
        }
    }

    /** 校验 ALTER 自增列定义：仅类型约束（ALTER 场景不强制主键）。 */
    private static void validateAutoColumnDef(CreateTableStmt.ColumnDef def) {
        if (def.type() != DataType.INT && def.type() != DataType.BIGINT) {
            throw new SqlExecException("AUTO_INCREMENT column must be INT or BIGINT: " + def.name());
        }
    }

    /** 建表 Schema（P28：表名按当前库限定，Schema.tableName() 为 {@code db.} 前缀限定名）。 */
    private static Schema buildSchema(CreateTableStmt stmt, String tableName) {
        List<Schema.Column> cols = new ArrayList<>();
        for (CreateTableStmt.ColumnDef c : stmt.columns()) {
            // P14：列级字符集/排序规则，未指定时继承表级默认，再缺省为默认字符集 + 二进制
            cols.add(resolveColumn(c, stmt.defaultCharset(), stmt.defaultCollation()));
        }
        int pk = -1;
        String pkName = stmt.primaryKeyColumn();
        if (pkName != null) {
            for (int i = 0; i < cols.size(); i++) {
                if (cols.get(i).name().equalsIgnoreCase(pkName)) {
                    pk = i;
                    break;
                }
            }
            if (pk < 0) {
                throw new SqlExecException("primary key column not found: " + pkName);
            }
        }
        // P26 约束：列级 UNIQUE + 表级 UNIQUE (col...) 合并为唯一约束列表
        List<UniqueConstraint> uniques = null;
        for (CreateTableStmt.ColumnDef c : stmt.columns()) {
            if (c.unique()) {
                if (uniques == null) {
                    uniques = new ArrayList<>();
                }
                uniques.add(new UniqueConstraint(c.name()));
            }
        }
        if (stmt.uniqueKeys() != null) {
            for (List<String> uCols : stmt.uniqueKeys()) {
                if (uniques == null) {
                    uniques = new ArrayList<>();
                }
                uniques.add(new UniqueConstraint(uCols));
            }
        }
        return new Schema(tableName, cols, pk, uniques, stmt.foreignKeys(), stmt.partition());
    }

    /**
     * 列定义 → Schema.Column（CREATE TABLE / ALTER ADD-MODIFY 共用）。
     *
     * @param defaultCharset  缺省字符集名（列级未指定时）
     * @param defaultCollation 缺省排序规则名（列级未指定时）
     */
    private static Schema.Column resolveColumn(CreateTableStmt.ColumnDef c,
                                              String defaultCharset, String defaultCollation) {
        String csName = c.charset() != null ? c.charset() : defaultCharset;
        String colName = c.collation() != null ? c.collation() : defaultCollation;
        Charset cs = CharsetCodec.resolve(csName == null ? CharsetCodec.DEFAULT_CHARSET.name() : csName);
        Collation collation = CollationRegistry.resolve(colName, cs);
        // B10：携带声明长度（VARCHAR(n) 的 n；ColumnDef 可能为 null）
        return new Schema.Column(c.name(), c.type(), !c.notNull(), cs, collation, c.length());
    }

    /**
     * ALTER 专用：ADD COLUMN 缺省继承表级默认（取第 0 列字符集/排序规则，CREATE TABLE 时
     * 表级 DEFAULT CHARSET 已摊到各列）；MODIFY COLUMN 未指定时继承目标列现有定义
     * （避免无意的重编码），指定则按新定义解析。
     */
    private static Schema.Column resolveColumn(CreateTableStmt.ColumnDef c, Schema table, int existingIndex) {
        Schema.Column existing = existingIndex >= 0 ? table.column(existingIndex) : null;
        String defaultCs = existing != null ? existing.charset().name() : table.column(0).charset().name();
        String defaultCol = existing != null ? existing.collation().name() : table.column(0).collation().name();
        return resolveColumn(c, defaultCs, defaultCol);
    }

    /** NOT NULL 列不允许 NULL。 */
    /**
     * #44：编码列值并强制 VARCHAR(n) 字符数上限（DML 写路径）。n 未声明（length() null/≤0）不校验。
     * 点查/索引探测的常量编码不经过此方法——越界常量应回退扫描而非报错（与 #43 INT 越界同策略）。
     */
    private static byte[] encodeColumn(Schema.Column col, Object v) {
        byte[] bytes = Values.encode(col.type(), v, col.charset());
        Integer maxLen = col.length();
        if (maxLen != null && maxLen > 0 && bytes != null && col.type() == DataType.VARCHAR) {
            String text = new String(bytes, col.charset());
            if (text.codePointCount(0, text.length()) > maxLen) {
                throw new SqlExecException("value too long for column '" + col.name()
                        + "' (max " + maxLen + " characters)");
            }
        }
        return bytes;
    }

    private static void checkNotNull(Schema s, byte[][] vals) {
        for (int i = 0; i < vals.length; i++) {
            if (!s.column(i).nullable() && vals[i] == null) {
                throw new SqlExecException("column '" + s.column(i).name() + "' cannot be null");
            }
        }
    }

    // ==================== 投影构建 ====================

    private List<Projection.Item> buildProjection(List<SelectStmt.SelectItem> items,
                                                  TupleSchema sourceSchema,
                                                  Map<String, Set<String>> readable) {
        List<Projection.Item> out = new ArrayList<>();
        for (SelectStmt.SelectItem item : items) {
            Expression e = item.expr();
            if (e instanceof StarExpr) {
                StarExpr star = (StarExpr) e;
                boolean expanded = false;
                for (int i = 0; i < sourceSchema.size(); i++) {
                    TupleSchema.Col c = sourceSchema.col(i);
                    if (star.qualifier() == null
                            || (c.table != null && c.table.equalsIgnoreCase(star.qualifier()))) {
                        // P13 列级：无权列在 SELECT * 中自动裁剪
                        if (c.table != null) {
                            Set<String> allowed = readable.get(c.table.toLowerCase(Locale.ROOT));
                            if (allowed != null && !allowed.contains(c.column.toLowerCase(Locale.ROOT))) {
                                continue;
                            }
                        }
                        out.add(new Projection.Item(new ColumnRefExpr(c.table, c.column),
                                c.column, c.type == null ? "" : c.type.name(), c.collation));
                        expanded = true;
                    }
                }
                if (!expanded) {
                    throw new SqlExecException("no columns match: " + star);
                }
            } else {
                out.add(new Projection.Item(e,
                        item.alias() != null ? item.alias() : deriveName(e),
                        deriveTypeName(e, sourceSchema),
                        deriveCollation(e, sourceSchema)));
            }
        }
        return out;
    }

    /** P31：把窗口列（__winN）的投影类型名补为窗口函数返回类型。 */
    private static List<Projection.Item> patchWindowTypes(List<Projection.Item> projection,
                                                          List<WindowCallExpr> calls,
                                                          TupleSchema baseSchema) {
        List<Projection.Item> out = new ArrayList<>(projection.size());
        for (Projection.Item it : projection) {
            Expression e = it.expr;
            String t = "";
            if (e instanceof ColumnRefExpr) {
                ColumnRefExpr ref = (ColumnRefExpr) e;
                if (ref.table() == null && ref.column() != null && ref.column().startsWith("__win")) {
                    int idx = parseIntSafely(ref.column().substring(5));
                    if (idx >= 0 && idx < calls.size()) {
                        t = windowTypeName(calls.get(idx), baseSchema);
                    }
                }
            }
            if (!t.isEmpty()) {
                out.add(new Projection.Item(e, it.name, t, it.collation));
            } else {
                out.add(it);
            }
        }
        return out;
    }

    private static int parseIntSafely(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 窗口函数返回类型名（列名/显示用）。 */
    private static String windowTypeName(WindowCallExpr call, TupleSchema schema) {
        switch (call.name().toUpperCase(Locale.ROOT)) {
            case "ROW_NUMBER":
            case "RANK":
            case "DENSE_RANK":
            case "NTILE":
            case "COUNT":
                return "BIGINT";
            case "PERCENT_RANK":
            case "CUME_DIST":
            case "AVG":
                return "DOUBLE";
            case "SUM": {
                if (!call.args().isEmpty()) {
                    String t = deriveTypeName(call.args().get(0), schema);
                    return "DOUBLE".equals(t) || "FLOAT".equals(t) ? "DOUBLE" : "BIGINT";
                }
                return "BIGINT";
            }
            case "LAG":
            case "LEAD":
            case "FIRST_VALUE":
            case "LAST_VALUE":
            case "NTH_VALUE":
            case "MIN":
            case "MAX":
                if (!call.args().isEmpty()) {
                    return deriveTypeName(call.args().get(0), schema);
                }
                return "";
            default:
                return "";
        }
    }

    /**
     * P13 列脱敏：对有掩码的投影列替换返回值为脱敏值（不改底层存储）。
     * 列引用按别名解析物理表名；未限定列引用仅单表查询可解析。
     */
    private List<Object[]> applyMasks(List<Projection.Item> projection, Map<String, String> aliasToTable,
                                      String singleTable, List<Object[]> rows) {
        Mask[] masks = new Mask[projection.size()];
        boolean any = false;
        for (int i = 0; i < projection.size(); i++) {
            Expression e = projection.get(i).expr;
            if (!(e instanceof ColumnRefExpr)) {
                continue;
            }
            ColumnRefExpr ref = (ColumnRefExpr) e;
            String table = ref.table() != null
                    ? aliasToTable.get(ref.table().toLowerCase(Locale.ROOT)) : singleTable;
            if (table != null) {
                Mask m = accessController.maskFor(table, ref.column());
                if (m != null) {
                    masks[i] = m;
                    any = true;
                }
            }
        }
        if (!any) {
            return rows;
        }
        List<Object[]> out = new ArrayList<>(rows.size());
        for (Object[] r : rows) {
            Object[] copy = r.clone();
            for (int i = 0; i < masks.length; i++) {
                if (masks[i] != null) {
                    copy[i] = accessController.maskValue(masks[i].type(), copy[i]);
                }
            }
            out.add(copy);
        }
        return out;
    }

    /** 投影项 collation（P14）：列引用 → 来源列排序规则；计算列 → 默认二进制。 */
    private static Collation deriveCollation(Expression e, TupleSchema schema) {
        if (e instanceof ColumnRefExpr) {
            ColumnRefExpr ref = (ColumnRefExpr) e;
            int idx = ref.table() != null ? schema.indexOf(ref.table(), ref.column())
                    : schema.indexOfColumn(ref.column());
            if (idx >= 0 && schema.col(idx).collation != null) {
                return schema.col(idx).collation;
            }
        }
        return Collations.binary(CharsetCodec.DEFAULT_CHARSET);
    }

    private static String deriveName(Expression e) {
        if (e instanceof ColumnRefExpr) {
            return ((ColumnRefExpr) e).column();
        }
        return e.toString();
    }

    private static String deriveTypeName(Expression e, TupleSchema schema) {
        if (e instanceof ColumnRefExpr) {
            ColumnRefExpr ref = (ColumnRefExpr) e;
            int idx = ref.table() != null ? schema.indexOf(ref.table(), ref.column())
                    : schema.indexOfColumn(ref.column());
            if (idx >= 0 && schema.col(idx).type != null) {
                return schema.col(idx).type.name();
            }
            return "";
        }
        if (e instanceof LiteralExpr) {
            switch (((LiteralExpr) e).kind()) {
                case INT:
                    return "BIGINT";
                case DOUBLE:
                    return "DOUBLE";
                case STRING:
                    return "VARCHAR";
                case BOOL:
                    return "BOOLEAN";
                default:
                    return "";
            }
        }
        if (e instanceof FuncCallExpr) {
            String name = ((FuncCallExpr) e).name().toUpperCase(Locale.ROOT);
            if (name.equals("COUNT") || name.equals("SUM")) {
                return "BIGINT";
            }
            if (name.equals("AVG") || name.equals("RAND")) {
                return "DOUBLE";
            }
            switch (name) {
                case "LENGTH":
                case "CHAR_LENGTH":
                case "LOCATE":
                case "ASCII":
                case "SIGN":
                case "YEAR":
                case "MONTH":
                case "DAY":
                case "HOUR":
                case "MINUTE":
                case "SECOND":
                case "DATEDIFF":
                case "ABS":
                case "CEIL":
                case "FLOOR":
                case "MOD":
                case "TRUNCATE":
                case "GREATEST":
                case "LEAST":
                    return "BIGINT";
                case "NOW":
                case "CURDATE":
                case "CURTIME":
                    return "VARCHAR";
                default:
                    return ""; // 字符串/其它数值函数类型推导由执行期规范化保证（显示名留空）
            }
        }
        if (e instanceof WindowCallExpr) {
            return windowTypeName((WindowCallExpr) e, schema);
        }
        if (e instanceof ConvertExpr) {
            return "VARCHAR";
        }
        if (e instanceof CastExpr) {
            return ((CastExpr) e).type().name();
        }
        if (e instanceof BetweenExpr || e instanceof InExpr
                || e instanceof ExistsExpr || e instanceof IsExpr) {
            return "BOOLEAN";
        }
        if (e instanceof CaseExpr) {
            // F2：取首个 THEN 分支的类型（所有分支结果类型一致是惯例）
            CaseExpr c = (CaseExpr) e;
            if (!c.whens().isEmpty()) {
                return deriveTypeName(c.whens().get(0).then(), schema);
            }
        }
        return "";
    }

    private static boolean isAggregateQuery(List<Projection.Item> items) {
        // #24 B6：递归检查表达式任意层嵌套的聚合（如 1+COUNT(*)），不再只认顶层 FuncCallExpr。
        for (Projection.Item it : items) {
            if (Functions.containsAggregate(it.expr)) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Expression> aliasMap(List<Projection.Item> items) {
        Map<String, Expression> map = new HashMap<>();
        for (Projection.Item it : items) {
            map.put(it.name.toLowerCase(Locale.ROOT), it.expr);
        }
        return map;
    }

    private static List<String> names(List<Projection.Item> items) {
        List<String> names = new ArrayList<>(items.size());
        for (Projection.Item it : items) {
            names.add(it.name);
        }
        return names;
    }

    private static List<String> types(List<Projection.Item> items) {
        List<String> types = new ArrayList<>(items.size());
        for (Projection.Item it : items) {
            types.add(it.typeName);
        }
        return types;
    }

    // ==================== 结果后处理 ====================

    /** DISTINCT：按输出行内容去重（保留首次出现）；各列按投影项 collation 判等（P14）。哈希 O(n)。 */
    private static List<Object[]> distinct(List<Object[]> rows, Collation[] cols) {
        Set<DistinctKey> seen = new HashSet<>();
        List<Object[]> out = new ArrayList<>();
        for (Object[] r : rows) {
            if (seen.add(new DistinctKey(r, cols))) {
                out.add(r);
            }
        }
        return out;
    }

    private static Collation[] projectionCollations(List<Projection.Item> items) {
        Collation[] cols = new Collation[items.size()];
        for (int i = 0; i < items.size(); i++) {
            cols[i] = items.get(i).collation;
        }
        return cols;
    }

    /** DISTINCT 去重键：按各列 collation 的 keyEquals/keyHash 判等（数值跨类型归一化，同行判等语义）。 */
    private static final class DistinctKey {
        private final Object[] values;
        private final Collation[] collations;

        DistinctKey(Object[] values, Collation[] collations) {
            this.values = values;
            this.collations = collations;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof DistinctKey)) {
                return false;
            }
            DistinctKey k = (DistinctKey) o;
            for (int i = 0; i < values.length; i++) {
                if (!Values.keyEquals(values[i], k.values[i], collations[i])) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public int hashCode() {
            int h = 1;
            for (int i = 0; i < values.length; i++) {
                h = 31 * h + Values.keyHash(values[i], collations[i]);
            }
            return h;
        }
    }

    /**
     * 把引擎 DML 的裸 {@link IllegalArgumentException} 转成规范 SQL 错误（P29 错误码）：
     * 消息含 "duplicate"（主键/唯一冲突）→ {@link ErrorCode#DUPLICATE_KEY}，其余 → 通用执行错误。
     */
    private static SqlExecException dmlError(String op, IllegalArgumentException ex) {
        String msg = ex.getMessage();
        if (msg != null && msg.toLowerCase(Locale.ROOT).contains("duplicate")) {
            return new SqlExecException(ErrorCode.DUPLICATE_KEY, msg, ex);
        }
        return new SqlExecException(msg == null ? op + " failed" : msg, ex);
    }

    /**
     * 拉取全部结果行；分页（非 DISTINCT）时只保留目标窗口，避免大表全量物化（P2 优化）。
     * <p>
     * 正向页（page ≥ 0）取前 {@code (page+1)*size} 行后停止拉取；倒数页（page = -N）用
     * 定长滚动窗口只保留最后 {@code N*size} 行；行偏移分页（offset ≠ null，LIMIT/OFFSET）
     * 保留 {@code offset + size} 行（跳过前 offset 行）。DISTINCT 需全量行去重，不裁剪。
     * <p>
     * 截断窗口不改变语义：后续 {@link #paginate} 在窗口内重新切片，结果与全量物化一致。
     */
    private static List<Object[]> collectRows(Operator source, int page, Integer size, Integer offset,
                                              boolean distinct) {
        // #60：SIZE/LIMIT 0 → 空结果（不拉取源行；避免下方 keep=0 的 ArrayDeque(0) 越界）
        if (size != null && size == 0) {
            return new ArrayList<>();
        }
        if (size == null || distinct) {
            List<Object[]> all = new ArrayList<>();
            Tuple t;
            while ((t = source.next()) != null) {
                all.add(t.values());
            }
            return all;
        }
        long keepLong = offset != null
                ? (long) offset + size
                : (page < 0 ? (long) -page * size : ((long) page + 1) * size);
        int keep = (int) Math.min(Integer.MAX_VALUE, keepLong);
        java.util.ArrayDeque<Object[]> window = new java.util.ArrayDeque<>(Math.min(keep, 8192));
        Tuple t;
        while ((t = source.next()) != null) {
            if ((offset != null || page >= 0) && window.size() >= keep) {
                break; // 正向分页：已收集足量行，停止拉取
            }
            window.addLast(t.values());
            if (offset == null && page < 0 && window.size() > keep) {
                window.pollFirst(); // 从后向前：滚动窗口丢弃最早行
            }
        }
        return new ArrayList<>(window);
    }

    /**
     * 分页：offset ≠ null（LIMIT/OFFSET）时从 offset 行起取 size 行；否则 page ≥ 0 时取第
     * page 页（0 起始），page = -N 时取倒数第 N 页（从后向前对齐页尾，末页满 size，余数页在前）。
     * size 为 null 时不裁剪；size 0（#60）在 {@link #collectRows} 已短路为空结果，此处兜底返回空。
     */
    private static List<Object[]> paginate(List<Object[]> rows, int page, Integer size, Integer offset) {
        if (size == null || size <= 0) {
            return rows;
        }
        int total = rows.size();
        int start;
        int end;
        if (offset != null) {
            start = (int) Math.min((long) offset, total);
            end = (int) Math.min(total, (long) offset + size);
        } else if (page < 0) {
            // 倒数第 n 页：以页尾对齐，末页取最后 size 行，向前逐页递推
            int n = -page;
            start = (int) Math.max(0, (long) total - (long) n * size);
            end = (int) Math.max(0, (long) total - (long) (n - 1) * size);
        } else {
            start = (int) Math.min((long) page * size, total);
            end = Math.min(total, start + size);
        }
        if (start >= total || start >= end) {
            return new ArrayList<>();
        }
        return rows.subList(start, end);
    }

    /**
     * #32 P4：ORDER BY 分页时只保留「输出序前 K 行」所需的 K，供 {@link OrderByOp} 走有界堆部分排序。
     * <p>
     * K = 目标窗口末尾（向后翻页）/行偏移末尾（LIMIT/OFFSET）；DISTINCT 需全量行去重、
     * 倒数页需全量排序取尾部、无分页则全量排序，均返回 0（OrderByOp 走全量排序路径）。
     * 返回 0 或 K=0 也复用全量排序，语义等价且正确。
     */
    private static int orderByTopN(SelectStmt stmt) {
        if (stmt.distinct() || stmt.size() == null || stmt.size() <= 0) {
            return 0;
        }
        long keep;
        if (stmt.offset() != null) {
            keep = (long) stmt.offset() + stmt.size();
        } else if (stmt.page() < 0) {
            return 0; // 倒数页：需全量排序取尾部，无 TOP-N
        } else {
            keep = ((long) stmt.page() + 1) * stmt.size();
        }
        if (keep <= 0 || keep > Integer.MAX_VALUE) {
            return 0;
        }
        return (int) keep;
    }

    // ==================== 工具 ====================

    private Schema requireSchema(String table) {
        Schema s = engine.schema(table);
        if (s == null) {
            throw new SqlExecException(ErrorCode.TABLE_NOT_FOUND, "no such table: " + table);
        }
        return s;
    }

    /** 纯内存序列存储：引擎未实现 {@link SequenceStore}（row_mvcc/col_*）时用，序列不落盘。 */
    private static final class NoopSequenceStore implements SequenceStore {
        @Override
        public java.util.Map<String, com.github.obhen233.engine.SequenceData> loadSequences() {
            return new HashMap<>();
        }

        @Override
        public void persistSequence(com.github.obhen233.engine.SequenceData data) {
            // 纯内存：不落盘
        }

        @Override
        public void removeSequence(String name) {
            // 纯内存：不落盘
        }
    }
}
