package com.github.obhen233.sql;

import com.github.obhen233.auth.system.Mask;
import com.github.obhen233.auth.system.Privilege;
import com.github.obhen233.sql.ast.AccountStmt;
import com.github.obhen233.sql.ast.AlterTableStmt;
import com.github.obhen233.sql.ast.BackupStmt;
import com.github.obhen233.sql.ast.GrantStmt;
import com.github.obhen233.sql.ast.LoginStmt;
import com.github.obhen233.sql.ast.LogoutStmt;
import com.github.obhen233.sql.ast.MaskStmt;
import com.github.obhen233.sql.ast.PolicyStmt;
import com.github.obhen233.sql.ast.BetweenExpr;
import com.github.obhen233.sql.ast.BinaryExpr;
import com.github.obhen233.sql.ast.BlockStmt;
import com.github.obhen233.sql.ast.CallStmt;
import com.github.obhen233.sql.ast.CaseExpr;
import com.github.obhen233.sql.ast.CastExpr;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.ConvertExpr;
import com.github.obhen233.sql.ast.ExistsExpr;
import com.github.obhen233.sql.ast.InExpr;
import com.github.obhen233.sql.ast.IsExpr;
import com.github.obhen233.sql.ast.CreateIndexStmt;
import com.github.obhen233.sql.ast.CreateTableStmt;
import com.github.obhen233.sql.ast.DeclareStmt;
import com.github.obhen233.sql.ast.DatabaseStmt;
import com.github.obhen233.sql.ast.DeleteStmt;
import com.github.obhen233.sql.ast.DropIndexStmt;
import com.github.obhen233.sql.ast.DropTableStmt;
import com.github.obhen233.sql.ast.ShowStmt;
import com.github.obhen233.sql.ast.UseStmt;
import com.github.obhen233.sql.ast.EventStmt;
import com.github.obhen233.sql.ast.ExplainStmt;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.FlashbackStmt;
import com.github.obhen233.sql.ast.FuncCallExpr;
import com.github.obhen233.sql.ast.IfStmt;
import com.github.obhen233.sql.ast.InsertStmt;
import com.github.obhen233.sql.ast.LikeExpr;
import com.github.obhen233.sql.ast.LiteralExpr;
import com.github.obhen233.sql.ast.NextValueForExpr;
import com.github.obhen233.sql.ast.ProcedureStmt;
import com.github.obhen233.sql.ast.ReturnStmt;
import com.github.obhen233.sql.ast.SignalStmt;
import com.github.obhen233.sql.ast.TriggerStmt;
import com.github.obhen233.sql.ast.ViewStmt;
import com.github.obhen233.sql.ast.WhileStmt;
import com.github.obhen233.sql.ast.PurgeBinlogStmt;
import com.github.obhen233.sql.ast.RenameTableStmt;
import com.github.obhen233.sql.ast.RestoreStmt;
import com.github.obhen233.sql.ast.SequenceStmt;
import com.github.obhen233.sql.ast.SetDialectStmt;
import com.github.obhen233.sql.ast.SetStmt;
import com.github.obhen233.sql.ast.SelectStmt;
import com.github.obhen233.sql.ast.StarExpr;
import com.github.obhen233.sql.ast.Statement;
import com.github.obhen233.sql.ast.TransactionStmt;
import com.github.obhen233.sql.ast.TruncateStmt;
import com.github.obhen233.sql.ast.UnaryExpr;
import com.github.obhen233.sql.ast.UnionStmt;
import com.github.obhen233.sql.ast.UpdateStmt;
import com.github.obhen233.sql.ast.WindowCallExpr;
import com.github.obhen233.sql.ast.WindowSpec;
import com.github.obhen233.sql.ast.WithStmt;
import com.github.obhen233.sql.dialect.Dialect;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.constraint.FkAction;
import com.github.obhen233.type.constraint.ForeignKeyDef;
import com.github.obhen233.type.constraint.PartitionDef;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 递归下降语法分析器：SQL 文本 → {@link Statement} AST。
 * <p>
 * 支持语句：SELECT（DISTINCT / 投影 / FROM / WHERE / ORDER BY / PAGE+SIZE 分页，PAGE 可为负数 -N = 倒数第 N 页）、
 * INSERT（列清单 + 多行 VALUES）、UPDATE（SET 多赋值 + WHERE）、DELETE（FROM + WHERE）、
 * CREATE TABLE（列类型 INT/BIGINT/FLOAT/DOUBLE/VARCHAR(n)/VARBINARY + NOT NULL +
 * 列级/表级 PRIMARY KEY）、CREATE INDEX / DROP INDEX / DROP TABLE / TRUNCATE [TABLE] /
 * RENAME TABLE a TO b / ALTER TABLE（ADD/DROP/MODIFY/RENAME COLUMN，P22）、
 * BEGIN / COMMIT / ROLLBACK（事务控制，P9 起）。
 * <p>
 * 表达式优先级（低 → 高）：OR &gt; AND &gt; NOT &gt; 比较(= != &lt; &gt; &lt;= &gt;=) &gt;
 * 加减 &gt; 乘除 &gt; 一元(+ -) &gt; 主元（列引用、限定表名、通配星号、函数调用、括号、字面量）。
 * 错误统一抛带行列号的 {@link SqlParseException}。
 */
public final class Parser {

    /** 表达式最大嵌套深度（#37 F3）：防递归下降对上万层嵌套括号/函数/CASE/子查询触发 StackOverflowError。
     *  正常 SQL 极少超过数十层；超限抛带行列号的 {@link SqlParseException} 而非 SOE。 */
    private static final int MAX_EXPR_DEPTH = 200;

    private final List<Token> tokens;
    private final Dialect dialect; // P21 SQL 方言（|| / ILIKE / :: / LIMIT 微调）
    private int idx;
    private int exprDepth;

    private Parser(String sql) {
        this(sql, Dialect.DIATOM);
    }

    private Parser(String sql, Dialect dialect) {
        this.tokens = new Lexer(sql, dialect).tokenize();
        this.dialect = dialect == null ? Dialect.DIATOM : dialect;
    }

    /** 便捷入口：解析一条完整语句（允许结尾分号；DiatomDB 原生方言）。 */
    public static Statement parse(String sql) {
        return new Parser(sql).parse();
    }

    /** 按指定方言解析一条完整语句（P21：SET DIALECT 后按会话方言解析）。 */
    public static Statement parse(String sql, Dialect dialect) {
        return new Parser(sql, dialect).parse();
    }

    /** 解析独立表达式（P13 RLS 策略谓词）：恰好一个表达式，结尾须到 EOF。 */
    public static Expression parseExpression(String sql) {
        Parser p = new Parser(sql);
        Expression e = p.parseExpr();
        p.skipSemicolons();
        p.expect(TokenType.EOF, "unexpected token after expression: '" + p.peek().text() + "'");
        return e;
    }

    /** 解析一条语句；SQL 文本须恰好一条完整语句（可含结尾分号）。 */
    public Statement parse() {
        skipSemicolons();
        Statement stmt = parseStatement();
        skipSemicolons();
        expect(TokenType.EOF, "unexpected token after statement: '" + peek().text() + "'");
        return stmt;
    }

    // ==================== 语句分发 ====================

    private Statement parseStatement() {
        switch (peek().type()) {
            case SELECT:
                return parseSelectOrUnion();
            case WITH:
                return parseWith();
            case INSERT:
                return parseInsert();
            case UPDATE:
                return parseUpdate();
            case DELETE:
                return parseDelete();
            case CREATE:
                if (peek(1).type() == TokenType.TABLE) {
                    return parseCreateTable();
                }
                // P28 多库：CREATE DATABASE / CREATE SCHEMA（SCHEMA 是 DATABASE 别名）
                if (peek(1).type() == TokenType.DATABASE || peek(1).type() == TokenType.SCHEMA) {
                    return parseCreateDatabase();
                }
                if (peek(1).type() == TokenType.SEQUENCE) {
                    return parseCreateSequence();
                }
                if (peek(1).type() == TokenType.EVENT) {
                    return parseCreateEvent();
                }
                if (peekIs(1, "USER") || peekIs(1, "ROLE")) {
                    return parseCreateAccount();
                }
                if (peekIs(1, "POLICY")) {
                    return parseCreatePolicy();
                }
                if (peekIs(1, "MASK")) {
                    return parseCreateMask();
                }
                // P21 存储对象：VIEW（含 OR REPLACE / MATERIALIZED）/ PROCEDURE / FUNCTION / TRIGGER
                if (peek(1).type() == TokenType.VIEW
                        || peek(1).type() == TokenType.MATERIALIZED
                        || peek(1).type() == TokenType.OR) { // CREATE OR REPLACE VIEW
                    return parseCreateView();
                }
                if (peek(1).type() == TokenType.PROCEDURE
                        || peek(1).type() == TokenType.FUNCTION) {
                    return parseCreateProcedure();
                }
                if (peek(1).type() == TokenType.TRIGGER) {
                    return parseCreateTrigger();
                }
                return parseCreateIndex();
            case DROP:
                return parseDrop();
            case LOGIN:
                return parseLogin();
            case LOGOUT:
                return parseLogout();
            case GRANT:
                return parseGrant(false);
            case REVOKE:
                return parseGrant(true);
            case TRUNCATE:
                return parseTruncate();
            case RENAME:
                return parseRenameTable();
            case ALTER:
                if (peek(1).type() == TokenType.EVENT) {
                    return parseAlterEvent();
                }
                return parseAlterTable();
            case BEGIN:
            case COMMIT:
            case ROLLBACK:
                return parseTransactionStmt();
            case EXPLAIN:
                return parseExplain();
            case BACKUP:
                return parseBackup();
            case RESTORE:
                return parseRestore();
            case FLASHBACK:
                return parseFlashback();
            case PURGE:
                return parsePurgeBinlog();
            case SET:
                return parseSet();
            case CALL:
                return parseCall();
            case REFRESH:
                return parseRefreshView();
            case USE:
                return parseUse();
            case SHOW:
                return parseShow();
            default:
                throw err(peek(), "expected statement, got '" + peek().text() + "'");
        }
    }

    /** P21 CALL 存储过程。 */
    private CallStmt parseCall() {
        expectKeyword(TokenType.CALL);
        String name = expectIdentifier();
        expect(TokenType.LPAREN, "expected '(' after CALL " + name);
        List<Expression> args = new ArrayList<>();
        if (!check(TokenType.RPAREN)) {
            do {
                args.add(parseExpr());
            } while (match(TokenType.COMMA));
        }
        expect(TokenType.RPAREN, "missing ')' after CALL arguments");
        return new CallStmt(name, args);
    }

    /** P21 REFRESH MATERIALIZED VIEW name。 */
    private ViewStmt parseRefreshView() {
        expectKeyword(TokenType.REFRESH);
        expectKeyword(TokenType.MATERIALIZED);
        expectKeyword(TokenType.VIEW);
        return new ViewStmt(ViewStmt.Action.REFRESH, expectIdentifier());
    }

    /** SET DIALECT [=] mysql|postgres|diatom（P21 方言）；或过程/触发器内 {@code SET [NEW.|OLD.]var = expr}。 */
    private Statement parseSet() {
        expectKeyword(TokenType.SET);
        if (matchKeyword(TokenType.DIALECT)) {
            match(TokenType.EQ); // 允许 SET DIALECT = postgres 或 SET DIALECT postgres
            Dialect d = Dialect.fromName(expectIdentifier());
            return new SetDialectStmt(d);
        }
        // 变量/列赋值（存储过程帧内变量或触发器 NEW./OLD. 列；顶层执行由 Executor 拒绝）
        String var = expectIdentifier();
        String table = null;
        if (match(TokenType.DOT)) {
            table = var; // NEW.col / OLD.col（触发器行绑定列）
            var = expectIdentifier();
        }
        expect(TokenType.EQ, "expected '=' in SET, got '" + peek().text() + "'");
        return new SetStmt(table, var, parseExpr());
    }

    // ==================== P22 完整 DDL ====================

    /** CREATE INDEX idx ON t (col)。 */
    private CreateIndexStmt parseCreateIndex() {
        expectKeyword(TokenType.CREATE);
        expectKeyword(TokenType.INDEX);
        String indexName = expectIdentifier();
        expectKeyword(TokenType.ON);
        String table = parseTableName();
        expect(TokenType.LPAREN, "expected '(' after index column");
        String column = expectIdentifier();
        expect(TokenType.RPAREN, "expected ')' after index column");
        return new CreateIndexStmt(indexName, table, column);
    }

    /** DROP TABLE t / DROP SEQUENCE s / DROP EVENT e / DROP INDEX idx ON t / P13 账户与策略掩码。 */
    private Statement parseDrop() {
        expectKeyword(TokenType.DROP);
        // P28 多库：DROP DATABASE / DROP SCHEMA（SCHEMA 是 DATABASE 别名）
        if (matchKeyword(TokenType.DATABASE) || matchKeyword(TokenType.SCHEMA)) {
            boolean ifExists = false;
            if (matchKeyword(TokenType.IF)) {
                if (!matchKeyword(TokenType.EXISTS)) {
                    throw err(peek(), "expected EXISTS after IF, got '" + peek().text() + "'");
                }
                ifExists = true;
            }
            return new DatabaseStmt(DatabaseStmt.Action.DROP, expectIdentifier(), false, ifExists,
                    null, null);
        }
        if (matchKeyword(TokenType.TABLE)) {
            return new DropTableStmt(parseTableName());
        }
        if (matchKeyword(TokenType.SEQUENCE)) {
            return new SequenceStmt(expectIdentifier());
        }
        if (matchKeyword(TokenType.EVENT)) {
            return new EventStmt(EventStmt.Action.DROP, expectIdentifier());
        }
        if (matchIdentifier("USER")) {
            String[] uh = parseUserHost();
            return new AccountStmt(AccountStmt.Op.DROP_USER, uh[0], null, uh[1]);
        }
        if (matchIdentifier("ROLE")) {
            return new AccountStmt(AccountStmt.Op.DROP_ROLE, expectString(), null);
        }
        if (matchIdentifier("POLICY")) {
            expectKeyword(TokenType.ON);
            return new PolicyStmt(true, expectIdentifier(), null, null);
        }
        if (matchIdentifier("MASK")) {
            expectKeyword(TokenType.ON);
            String table = expectIdentifier();
            expect(TokenType.LPAREN, "expected '(' after mask table");
            String column = expectIdentifier();
            expect(TokenType.RPAREN, "expected ')' after mask column");
            return new MaskStmt(true, table, column, null);
        }
        // P21 存储对象：DROP VIEW / PROCEDURE / FUNCTION / TRIGGER
        if (matchKeyword(TokenType.VIEW)) {
            return new ViewStmt(ViewStmt.Action.DROP, expectIdentifier());
        }
        if (matchKeyword(TokenType.PROCEDURE)) {
            return new ProcedureStmt(ProcedureStmt.Action.DROP, ProcedureStmt.Kind.PROCEDURE, expectIdentifier());
        }
        if (matchKeyword(TokenType.FUNCTION)) {
            return new ProcedureStmt(ProcedureStmt.Action.DROP, ProcedureStmt.Kind.FUNCTION, expectIdentifier());
        }
        if (matchKeyword(TokenType.TRIGGER)) {
            return new TriggerStmt(TriggerStmt.Action.DROP, expectIdentifier());
        }
        expectKeyword(TokenType.INDEX);
        String indexName = expectIdentifier();
        expectKeyword(TokenType.ON);
        String table = parseTableName();
        return new DropIndexStmt(indexName, table);
    }

    // ==================== P13 认证 / 授权 / RLS / 脱敏 ====================

    /** LOGIN 'user' PASSWORD 'pass'。 */
    private LoginStmt parseLogin() {
        expectKeyword(TokenType.LOGIN);
        String user = expectString();
        String password = "";
        if (matchIdentifier("PASSWORD")) {
            password = expectString();
        }
        return new LoginStmt(user, password);
    }

    /** LOGOUT。 */
    private LogoutStmt parseLogout() {
        expectKeyword(TokenType.LOGOUT);
        return new LogoutStmt();
    }

    /** CREATE USER 'u'[@'host'] [PASSWORD 'p'] / CREATE ROLE 'r'。 */
    private AccountStmt parseCreateAccount() {
        expectKeyword(TokenType.CREATE);
        if (matchIdentifier("USER")) {
            String[] uh = parseUserHost();
            String password = "";
            if (matchIdentifier("PASSWORD")) {
                password = expectString();
            }
            return new AccountStmt(AccountStmt.Op.CREATE_USER, uh[0], password, uh[1]);
        }
        expectIdentifier(); // ROLE（分发已确认）
        String name = expectString();
        return new AccountStmt(AccountStmt.Op.CREATE_ROLE, name, null);
    }

    // ==================== P28 多库 / 信息模式 ====================

    /**
     * CREATE DATABASE [IF NOT EXISTS] name [DEFAULT ENGINE=...] [DB_MODE row|column|mix]；
     * SCHEMA 是 DATABASE 别名（分发已确认 DATABASE 或 SCHEMA 关键字）。
     */
    private DatabaseStmt parseCreateDatabase() {
        expectKeyword(TokenType.CREATE);
        advance(); // DATABASE 或 SCHEMA
        boolean ifNotExists = false;
        if (matchKeyword(TokenType.IF)) {
            if (!matchKeyword(TokenType.NOT)) {
                throw err(peek(), "expected NOT after IF, got '" + peek().text() + "'");
            }
            if (!matchKeyword(TokenType.EXISTS)) {
                throw err(peek(), "expected EXISTS after IF NOT, got '" + peek().text() + "'");
            }
            ifNotExists = true;
        }
        String name = expectIdentifier();
        String defaultEngine = null;
        String mode = null;
        while (true) {
            // DEFAULT 是关键字（TokenType.DEFAULT），须用 matchKeyword（曾用 matchIdentifier 导致
            // CREATE DATABASE ... DEFAULT ENGINE= 解析失败，P33 修复）
            if (matchKeyword(TokenType.DEFAULT)) {
                expectIdentifier(); // ENGINE
                match(TokenType.EQ);
                defaultEngine = expectIdentifier();
            } else if (matchIdentifier("ENGINE")) {
                match(TokenType.EQ);
                defaultEngine = expectIdentifier();
            } else if (matchIdentifier("DB_MODE")) {
                mode = expectIdentifier();
            } else {
                break;
            }
        }
        return new DatabaseStmt(DatabaseStmt.Action.CREATE, name, ifNotExists, false, defaultEngine, mode);
    }

    /** USE name：切换当前数据库。 */
    private UseStmt parseUse() {
        expectKeyword(TokenType.USE);
        return new UseStmt(expectIdentifier());
    }

    /** SHOW DATABASES/TABLES/COLUMNS/USERS/GRANTS/VARIABLES/ENGINES（信息模式视图语法糖）。 */
    private ShowStmt parseShow() {
        expectKeyword(TokenType.SHOW);
        if (matchIdentifier("DATABASES")) {
            return new ShowStmt(ShowStmt.Kind.DATABASES, null, null, null, matchLikePattern());
        }
        if (matchIdentifier("TABLES")) {
            String db = null;
            if (matchKeyword(TokenType.FROM) || matchKeyword(TokenType.IN)) {
                db = expectIdentifier();
            }
            return new ShowStmt(ShowStmt.Kind.TABLES, null, db, null, matchLikePattern());
        }
        if (matchIdentifier("COLUMNS")) {
            expectKeyword(TokenType.FROM);
            String table = parseTableName();
            String db = null;
            if (matchKeyword(TokenType.FROM) || matchKeyword(TokenType.IN)) {
                db = expectIdentifier();
            }
            return new ShowStmt(ShowStmt.Kind.COLUMNS, table, db, null, matchLikePattern());
        }
        if (matchIdentifier("USERS")) {
            return new ShowStmt(ShowStmt.Kind.USERS, null, null, null, null);
        }
        if (matchIdentifier("GRANTS")) {
            String user = null;
            if (matchKeyword(TokenType.FOR)) {
                String[] uh = parseUserHost();
                user = uh[1] == null ? uh[0] : uh[0] + "@" + uh[1];
            }
            return new ShowStmt(ShowStmt.Kind.GRANTS, null, null, user, null);
        }
        if (matchIdentifier("VARIABLES")) {
            return new ShowStmt(ShowStmt.Kind.VARIABLES, null, null, null, matchLikePattern());
        }
        if (matchIdentifier("ENGINES")) {
            return new ShowStmt(ShowStmt.Kind.ENGINES, null, null, null, null);
        }
        throw err(peek(), "unsupported SHOW clause: '" + peek().text() + "'");
    }

    /** 可选的 {@code LIKE 'pattern'}；无则返回 null。 */
    private String matchLikePattern() {
        if (matchKeyword(TokenType.LIKE)) {
            return expectString();
        }
        return null;
    }

    /** CREATE POLICY ON t [FOR 'r',...|FOR ALL] USING (谓词)。 */
    private PolicyStmt parseCreatePolicy() {
        expectKeyword(TokenType.CREATE);
        expectIdentifier(); // POLICY（分发已确认）
        expectKeyword(TokenType.ON);
        String table = expectIdentifier();
        Set<String> roles = Collections.emptySet();
        if (match(TokenType.FOR)) {
            if (matchKeyword(TokenType.ALL)) {
                roles = Collections.emptySet();
            } else {
                roles = new LinkedHashSet<>();
                do {
                    roles.add(expectString());
                } while (match(TokenType.COMMA));
            }
        }
        expectKeyword(TokenType.USING);
        expect(TokenType.LPAREN, "expected '(' after USING");
        Expression predicate = parseExpr();
        expect(TokenType.RPAREN, "expected ')' after policy predicate");
        return new PolicyStmt(false, table, predicate.toString(), roles);
    }

    /** CREATE MASK ON t(col) AS FULL|PARTIAL|HASH。 */
    private MaskStmt parseCreateMask() {
        expectKeyword(TokenType.CREATE);
        expectIdentifier(); // MASK（分发已确认）
        expectKeyword(TokenType.ON);
        String table = expectIdentifier();
        expect(TokenType.LPAREN, "expected '(' after mask table");
        String column = expectIdentifier();
        expect(TokenType.RPAREN, "expected ')' after mask column");
        expectKeyword(TokenType.AS);
        Mask.Type type;
        if (matchIdentifier("FULL")) {
            type = Mask.Type.FULL;
        } else if (matchIdentifier("PARTIAL")) {
            type = Mask.Type.PARTIAL;
        } else if (match(TokenType.HASH) || matchIdentifier("HASH")) {
            type = Mask.Type.HASH;
        } else {
            throw err(peek(), "expected FULL/PARTIAL/HASH after AS, got '" + peek().text() + "'");
        }
        return new MaskStmt(false, table, column, type);
    }

    /**
     * GRANT/REVOKE：权限形态（{@code GRANT SELECT(a,b) ON t TO 'role'}）或
     * 角色形态（{@code GRANT 'role' TO 'user'}）。
     */
    private GrantStmt parseGrant(boolean revoke) {
        expectKeyword(revoke ? TokenType.REVOKE : TokenType.GRANT);
        // 权限形态：首 token 为动作（SELECT/INSERT/UPDATE/DELETE/ALL）
        Privilege.Action action = peekAction();
        if (action == null) {
            // 角色形态：GRANT 'role' TO 'user' / REVOKE 'role' FROM 'user'
            String role = expectString();
            expectKeyword(revoke ? TokenType.FROM : TokenType.TO);
            String user = expectString();
            return GrantStmt.role(revoke, role, user);
        }
        advance(); // 动作
        List<String> columns = new ArrayList<>();
        if (match(TokenType.LPAREN)) {
            // 列级：SELECT(a, b)
            do {
                columns.add(expectIdentifier());
            } while (match(TokenType.COMMA));
            expect(TokenType.RPAREN, "expected ')' after column list");
        }
        expectKeyword(TokenType.ON);
        List<Privilege> privs = new ArrayList<>();
        if (match(TokenType.STAR)) {
            privs.add(Privilege.global(action));
        } else {
            String table = parseTableName(); // P28：GRANT ON a.t 多库粒度
            if (columns.isEmpty()) {
                privs.add(Privilege.table(action, table));
            } else {
                for (String c : columns) {
                    privs.add(Privilege.column(action, table, c));
                }
            }
        }
        expectKeyword(revoke ? TokenType.FROM : TokenType.TO);
        String role = parseUserHost()[0];
        return GrantStmt.privilege(revoke, privs, role);
    }

    /** 权限动作识别（SELECT/INSERT/UPDATE/DELETE 关键字或标识符 ALL）；非动作返回 null。 */
    private Privilege.Action peekAction() {
        Token t = peek();
        switch (t.type()) {
            case SELECT:
                return Privilege.Action.SELECT;
            case INSERT:
                return Privilege.Action.INSERT;
            case UPDATE:
                return Privilege.Action.UPDATE;
            case DELETE:
                return Privilege.Action.DELETE;
            case ALL:
                return Privilege.Action.ALL;
            default:
                return null;
        }
    }

    /** 偏移处 token 是否为指定标识符文本（忽略大小写）。 */
    private boolean peekIs(int offset, String text) {
        Token t = peek(offset);
        return t.type() == TokenType.IDENTIFIER && t.text().equalsIgnoreCase(text);
    }

    /** CREATE EVENT name ON SCHEDULE EVERY n [SECOND|MINUTE|HOUR|DAY|WEEK] DO stmt（P26）。 */
    private EventStmt parseCreateEvent() {
        expectKeyword(TokenType.CREATE);
        expectKeyword(TokenType.EVENT);
        String name = expectIdentifier();
        expectKeyword(TokenType.ON);
        expectKeyword(TokenType.SCHEDULE);
        expectKeyword(TokenType.EVERY);
        int every = parseBoundedInt(1, "every");
        EventStmt.Unit unit = parseEventUnit();
        expectKeyword(TokenType.DO);
        Statement body = parseStatement();
        return new EventStmt(name, every, unit, body.toString());
    }

    /** ALTER EVENT name ENABLE|DISABLE（P26；MVP 不支持改调度/体）。 */
    private EventStmt parseAlterEvent() {
        expectKeyword(TokenType.ALTER);
        expectKeyword(TokenType.EVENT);
        String name = expectIdentifier();
        if (matchKeyword(TokenType.ENABLE)) {
            return new EventStmt(EventStmt.Action.ALTER, name, true);
        }
        if (matchKeyword(TokenType.DISABLE)) {
            return new EventStmt(EventStmt.Action.ALTER, name, false);
        }
        throw err(peek(), "expected ENABLE/DISABLE after ALTER EVENT " + name + ", got '" + peek().text() + "'");
    }

    /** 调度时间单位：SECOND/MINUTE/HOUR/DAY/WEEK。 */
    private EventStmt.Unit parseEventUnit() {
        if (matchKeyword(TokenType.SECOND)) {
            return EventStmt.Unit.SECOND;
        }
        if (matchKeyword(TokenType.MINUTE)) {
            return EventStmt.Unit.MINUTE;
        }
        if (matchKeyword(TokenType.HOUR)) {
            return EventStmt.Unit.HOUR;
        }
        if (matchKeyword(TokenType.DAY)) {
            return EventStmt.Unit.DAY;
        }
        if (matchKeyword(TokenType.WEEK)) {
            return EventStmt.Unit.WEEK;
        }
        throw err(peek(), "expected SECOND/MINUTE/HOUR/DAY/WEEK, got '" + peek().text() + "'");
    }

    // ==================== P21 存储对象：视图 / 存储过程 / 触发器 ====================

    /** CREATE [OR REPLACE] [MATERIALIZED] VIEW name AS SELECT ...。 */
    private ViewStmt parseCreateView() {
        expectKeyword(TokenType.CREATE);
        boolean replace = false;
        boolean materialized = false;
        if (matchKeyword(TokenType.OR)) {
            expectKeyword(TokenType.REPLACE);
            replace = true;
        }
        if (matchKeyword(TokenType.MATERIALIZED)) {
            materialized = true;
        }
        expectKeyword(TokenType.VIEW);
        String name = expectIdentifier();
        expectKeyword(TokenType.AS);
        SelectStmt select = parseSelect();
        return new ViewStmt(ViewStmt.Action.CREATE, name, replace, materialized, select);
    }

    /** CREATE [PROCEDURE|FUNCTION] name(params) [RETURNS type] body。 */
    private ProcedureStmt parseCreateProcedure() {
        expectKeyword(TokenType.CREATE);
        ProcedureStmt.Kind kind;
        if (matchKeyword(TokenType.PROCEDURE)) {
            kind = ProcedureStmt.Kind.PROCEDURE;
        } else {
            expectKeyword(TokenType.FUNCTION);
            kind = ProcedureStmt.Kind.FUNCTION;
        }
        String name = expectIdentifier();
        List<ProcedureStmt.Param> params = parseParams();
        DataType returnType = null;
        if (kind == ProcedureStmt.Kind.FUNCTION) {
            expectKeyword(TokenType.RETURNS);
            returnType = parseColumnType();
        }
        Statement body;
        if (check(TokenType.BEGIN)) {
            body = parseBlock();
        } else if (kind == ProcedureStmt.Kind.FUNCTION) {
            expectKeyword(TokenType.RETURN);
            body = new ReturnStmt(parseExpr());
        } else {
            throw err(peek(), "expected BEGIN for procedure body, got '" + peek().text() + "'");
        }
        return new ProcedureStmt(kind, name, params, returnType, body);
    }

    /** 参数表：{@code ( [IN|OUT|INOUT] name type, ... )}。 */
    private List<ProcedureStmt.Param> parseParams() {
        List<ProcedureStmt.Param> params = new ArrayList<>();
        expect(TokenType.LPAREN, "expected '(' before parameters");
        if (!check(TokenType.RPAREN)) {
            do {
                ProcedureStmt.Direction dir = ProcedureStmt.Direction.IN;
                if (matchKeyword(TokenType.IN)) {
                    dir = ProcedureStmt.Direction.IN;
                } else if (matchIdentifier("OUT")) {
                    dir = ProcedureStmt.Direction.OUT;
                } else if (matchIdentifier("INOUT")) {
                    dir = ProcedureStmt.Direction.INOUT;
                }
                String pname = expectIdentifier();
                params.add(new ProcedureStmt.Param(pname, dir, parseColumnType()));
            } while (match(TokenType.COMMA));
        }
        expect(TokenType.RPAREN, "missing ')' after parameters");
        return params;
    }

    /** CREATE TRIGGER name {BEFORE|AFTER} {INSERT|UPDATE|DELETE} ON t FOR EACH ROW body。 */
    private TriggerStmt parseCreateTrigger() {
        expectKeyword(TokenType.CREATE);
        expectKeyword(TokenType.TRIGGER);
        String name = expectIdentifier();
        TriggerStmt.Timing timing;
        if (matchKeyword(TokenType.BEFORE)) {
            timing = TriggerStmt.Timing.BEFORE;
        } else {
            expectKeyword(TokenType.AFTER);
            timing = TriggerStmt.Timing.AFTER;
        }
        TriggerStmt.Event event;
        if (matchKeyword(TokenType.INSERT)) {
            event = TriggerStmt.Event.INSERT;
        } else if (matchKeyword(TokenType.UPDATE)) {
            event = TriggerStmt.Event.UPDATE;
        } else {
            expectKeyword(TokenType.DELETE);
            event = TriggerStmt.Event.DELETE;
        }
        expectKeyword(TokenType.ON);
        String table = expectIdentifier();
        expectKeyword(TokenType.FOR);
        if (!matchIdentifier("EACH")) {
            throw err(peek(), "expected EACH after FOR, got '" + peek().text() + "'");
        }
        if (!matchIdentifier("ROW")) {
            throw err(peek(), "expected ROW after EACH, got '" + peek().text() + "'");
        }
        return new TriggerStmt(name, timing, event, table, parseProcStatement());
    }

    // ==================== P21 过程体语句（BEGIN...END 复合块） ====================

    /** 过程体语句：块语句（DECLARE/SET/IF/WHILE/CALL/SIGNAL/RETURN/BEGIN）或普通语句。 */
    private Statement parseProcStatement() {
        switch (peek().type()) {
            case DECLARE:
                return parseDeclare();
            case SET:
                return parseSet(); // SET var = expr 或 SET DIALECT
            case IF:
                return parseIf();
            case WHILE:
                return parseWhile();
            case CALL:
                return parseCall();
            case SIGNAL:
                return parseSignal();
            case RETURN:
                return parseReturn();
            case BEGIN:
                return parseBlock();
            default:
                return parseStatement();
        }
    }

    /** BEGIN 复合块：{@code BEGIN stmt; stmt; ... END}。 */
    private BlockStmt parseBlock() {
        expectKeyword(TokenType.BEGIN);
        List<Statement> stmts = parseProcStatementsUntil(TokenType.END);
        expectKeyword(TokenType.END);
        return new BlockStmt(stmts);
    }

    /** 解析语句序列直至（不含）指定结束关键字；分隔符分号可选。 */
    private List<Statement> parseProcStatementsUntil(TokenType end) {
        List<Statement> out = new ArrayList<>();
        while (true) {
            skipSemicolons();
            if (check(end)) {
                return out;
            }
            if (check(TokenType.EOF)) {
                throw err(peek(), "unexpected end of input, expected keyword " + end);
            }
            out.add(parseProcStatement());
        }
    }

    /** DECLARE var type [DEFAULT expr]。 */
    private DeclareStmt parseDeclare() {
        expectKeyword(TokenType.DECLARE);
        String var = expectIdentifier();
        DataType type = parseColumnType();
        Expression def = null;
        if (matchKeyword(TokenType.DEFAULT)) {
            def = parseExpr();
        }
        return new DeclareStmt(var, type, def);
    }

    /** IF cond THEN stmts [ELSEIF cond THEN stmts]* [ELSE stmts] END IF。 */
    private IfStmt parseIf() {
        expectKeyword(TokenType.IF);
        List<IfStmt.Branch> branches = new ArrayList<>();
        Expression cond = parseExpr();
        expectKeyword(TokenType.THEN);
        branches.add(new IfStmt.Branch(cond, new BlockStmt(parseIfBody())));
        while (matchKeyword(TokenType.ELSEIF)) {
            Expression c = parseExpr();
            expectKeyword(TokenType.THEN);
            branches.add(new IfStmt.Branch(c, new BlockStmt(parseIfBody())));
        }
        Statement elseBody = null;
        if (matchKeyword(TokenType.ELSE)) {
            elseBody = new BlockStmt(parseIfBody());
        }
        expectKeyword(TokenType.END);
        expectKeyword(TokenType.IF);
        return new IfStmt(branches, elseBody);
    }

    /** IF 分支体：语句序列直至（不含）END/ELSEIF/ELSE（IF 的结束标记，非普通语句）。 */
    private List<Statement> parseIfBody() {
        List<Statement> out = new ArrayList<>();
        while (true) {
            skipSemicolons();
            TokenType t = peek().type();
            if (t == TokenType.END || t == TokenType.ELSE || t == TokenType.ELSEIF) {
                return out;
            }
            if (t == TokenType.EOF) {
                throw err(peek(), "unexpected end of input, expected END IF");
            }
            out.add(parseProcStatement());
        }
    }

    /** WHILE cond DO stmts END WHILE。 */
    private WhileStmt parseWhile() {
        expectKeyword(TokenType.WHILE);
        Expression cond = parseExpr();
        expectKeyword(TokenType.DO);
        List<Statement> stmts = parseProcStatementsUntil(TokenType.END);
        expectKeyword(TokenType.END);
        expectKeyword(TokenType.WHILE);
        return new WhileStmt(cond, new BlockStmt(stmts));
    }

    /** SIGNAL SQLSTATE '45000' [SET MESSAGE_TEXT = '...']。 */
    private SignalStmt parseSignal() {
        expectKeyword(TokenType.SIGNAL);
        expectKeyword(TokenType.SQLSTATE);
        Token t = peek();
        if (t.type() != TokenType.STRING) {
            throw err(t, "expected SQLSTATE string, got '" + t.text() + "'");
        }
        advance();
        String sqlstate = t.text();
        String message = null;
        if (matchKeyword(TokenType.SET) && matchIdentifier("MESSAGE_TEXT")) {
            expect(TokenType.EQ, "expected '=' after MESSAGE_TEXT");
            Token m = peek();
            if (m.type() != TokenType.STRING) {
                throw err(m, "expected message string, got '" + m.text() + "'");
            }
            advance();
            message = m.text();
        }
        return new SignalStmt(sqlstate, message);
    }

    /** RETURN expr。 */
    private ReturnStmt parseReturn() {
        expectKeyword(TokenType.RETURN);
        return new ReturnStmt(parseExpr());
    }

    /** CREATE SEQUENCE s [START WITH n] [INCREMENT BY n] [MINVALUE n] [MAXVALUE n] [CYCLE|NOCYCLE]。 */
    private SequenceStmt parseCreateSequence() {
        expect(TokenType.CREATE);
        expectKeyword(TokenType.SEQUENCE);
        String name = expectIdentifier();
        Long start = null;
        Long increment = null;
        Long minValue = null;
        Long maxValue = null;
        boolean cycle = false;
        while (true) {
            if (matchIdentifier("START")) {
                if (!matchKeyword(TokenType.WITH)) {
                    throw err(peek(), "expected WITH, got '" + peek().text() + "'");
                }
                start = parseLongLiteral();
            } else if (matchIdentifier("INCREMENT")) {
                expectKeyword(TokenType.BY);
                increment = parseLongLiteral();
            } else if (matchIdentifier("MINVALUE")) {
                minValue = parseLongLiteral();
            } else if (matchIdentifier("MAXVALUE")) {
                maxValue = parseLongLiteral();
            } else if (matchIdentifier("CYCLE")) {
                cycle = true;
            } else if (matchIdentifier("NOCYCLE")) {
                cycle = false;
            } else {
                break;
            }
        }
        return new SequenceStmt(name, start, increment, minValue, maxValue, cycle);
    }

    /** TRUNCATE [TABLE] t。 */
    private TruncateStmt parseTruncate() {
        expectKeyword(TokenType.TRUNCATE);
        matchKeyword(TokenType.TABLE); // TABLE 可省略
        return new TruncateStmt(parseTableName());
    }

    /** RENAME TABLE a TO b。 */
    private RenameTableStmt parseRenameTable() {
        expectKeyword(TokenType.RENAME);
        expectKeyword(TokenType.TABLE);
        String oldName = parseTableName();
        expectKeyword(TokenType.TO);
        String newName = parseTableName();
        return new RenameTableStmt(oldName, newName);
    }

    /**
     * ALTER TABLE t …：{@code ALTER TABLE a RENAME TO b} → {@link RenameTableStmt}（前瞻 RENAME TO）；
     * 其余为列动作序列：ADD [COLUMN] coldef / DROP [COLUMN] col / MODIFY [COLUMN] coldef /
     * RENAME COLUMN a TO b，可逗号连接。
     */
    private Statement parseAlterTable() {
        expectKeyword(TokenType.ALTER);
        expectKeyword(TokenType.TABLE);
        String table = parseTableName();
        if (checkKeyword(TokenType.RENAME) && peek(1).type() == TokenType.TO) {
            expectKeyword(TokenType.RENAME);
            expectKeyword(TokenType.TO);
            return new RenameTableStmt(table, expectIdentifier());
        }
        List<AlterTableStmt.Action> actions = new ArrayList<>();
        do {
            actions.add(parseAlterAction());
        } while (match(TokenType.COMMA));
        return new AlterTableStmt(table, actions);
    }

    private AlterTableStmt.Action parseAlterAction() {
        if (matchKeyword(TokenType.ADD)) {
            matchKeyword(TokenType.COLUMN);
            if (matchKeyword(TokenType.UNIQUE)) { // P26：ADD UNIQUE (col...)
                expect(TokenType.LPAREN, "expected '(' after ADD UNIQUE");
                List<String> cols = parseIdentifierList();
                expect(TokenType.RPAREN);
                return new AlterTableStmt.AddUnique(cols);
            }
            return new AlterTableStmt.AddColumn(parseColumnDef());
        }
        if (matchKeyword(TokenType.DROP)) {
            matchKeyword(TokenType.COLUMN);
            if (matchKeyword(TokenType.UNIQUE)) { // P26：DROP UNIQUE (col...)
                expect(TokenType.LPAREN, "expected '(' after DROP UNIQUE");
                List<String> cols = parseIdentifierList();
                expect(TokenType.RPAREN);
                return new AlterTableStmt.DropUnique(cols);
            }
            return new AlterTableStmt.DropColumn(expectIdentifier());
        }
        if (matchKeyword(TokenType.MODIFY)) {
            matchKeyword(TokenType.COLUMN);
            return new AlterTableStmt.ModifyColumn(parseColumnDef());
        }
        if (matchKeyword(TokenType.RENAME)) {
            expectKeyword(TokenType.COLUMN);
            String oldName = expectIdentifier();
            expectKeyword(TokenType.TO);
            String newName = expectIdentifier();
            return new AlterTableStmt.RenameColumn(oldName, newName);
        }
        throw err(peek(), "expected ALTER action (ADD/DROP/MODIFY/RENAME COLUMN / ADD|DROP UNIQUE), got '" + peek().text() + "'");
    }

    /** 事务控制语句：BEGIN / COMMIT / ROLLBACK（无结构后续，直接消费关键字）。 */
    private TransactionStmt parseTransactionStmt() {
        TransactionStmt.Action action;
        switch (advance().type()) {
            case BEGIN:
                action = TransactionStmt.Action.BEGIN;
                break;
            case COMMIT:
                action = TransactionStmt.Action.COMMIT;
                break;
            case ROLLBACK:
                action = TransactionStmt.Action.ROLLBACK;
                break;
            default:
                throw err(peek(), "expected BEGIN/COMMIT/ROLLBACK");
        }
        return new TransactionStmt(action);
    }

    // ==================== SELECT ====================

    private SelectStmt parseSelect() {
        expect(TokenType.SELECT);
        boolean distinct = matchKeyword(TokenType.DISTINCT);

        List<SelectStmt.SelectItem> items = new ArrayList<>();
        do {
            items.add(parseSelectItem());
        } while (match(TokenType.COMMA));

        // P31：FROM 可选（SELECT 1 无 FROM，供递归 CTE 锚点 / 常量投影）。
        List<SelectStmt.TableSource> tables = new ArrayList<>();
        if (matchKeyword(TokenType.FROM)) {
            tables.add(parseTableSource());
            while (match(TokenType.COMMA)) {
                tables.add(parseTableSource());
            }
        }
        List<SelectStmt.Join> joins = new ArrayList<>();
        while (true) {
            boolean joined = false;
            if (matchKeyword(TokenType.JOIN)) {
                joined = true;
            } else if (matchKeyword(TokenType.INNER)) {
                expectKeyword(TokenType.JOIN);
                joined = true;
            }
            if (!joined) {
                break;
            }
            // F2：JOIN (SELECT ...) AS alias [ON ...] 派生表（parseSelect 自身消费 SELECT）
            if (match(TokenType.LPAREN)) {
                SelectStmt jsub = parseSelect();
                expect(TokenType.RPAREN, "missing ')' after derived table in JOIN");
                String jalias = parseAlias();
                if (jalias == null) {
                    throw err(peek(), "every derived table must have its own alias");
                }
                Expression on = null;
                if (matchKeyword(TokenType.ON)) {
                    on = parseExpr();
                }
                joins.add(new SelectStmt.Join(jsub, jalias, on));
                continue;
            }
            String jtable = expectIdentifier();
            String jalias = parseAlias();
            Expression on = null;
            if (matchKeyword(TokenType.ON)) {
                on = parseExpr();
            }
            joins.add(new SelectStmt.Join(jtable, jalias, on));
        }

        Expression where = null;
        if (matchKeyword(TokenType.WHERE)) {
            where = parseExpr();
        }

        // #38 F1：GROUP BY 键列表（表达式/列引用）+ HAVING 谓词（分组后过滤，可含聚合）
        List<Expression> groupBy = new ArrayList<>();
        if (matchKeyword(TokenType.GROUP)) {
            expectKeyword(TokenType.BY);
            do {
                groupBy.add(parseExpr());
            } while (match(TokenType.COMMA));
        }
        Expression having = null;
        if (matchKeyword(TokenType.HAVING)) {
            having = parseExpr();
        }

        List<SelectStmt.OrderItem> orderBy = new ArrayList<>();
        if (matchKeyword(TokenType.ORDER)) {
            expectKeyword(TokenType.BY);
            do {
                Expression e = parseExpr();
                boolean desc = false;
                if (matchKeyword(TokenType.ASC)) {
                    desc = false;
                } else if (matchKeyword(TokenType.DESC)) {
                    desc = true;
                }
                orderBy.add(new SelectStmt.OrderItem(e, desc));
            } while (match(TokenType.COMMA));
        }

        int page = 0;
        Integer size = null;
        Integer offset = null; // 行偏移分页（LIMIT/OFFSET）；null = 页号分页（PAGE/SIZE）
        if (matchKeyword(TokenType.PAGE)) {
            page = parsePage();
            if (!matchKeyword(TokenType.SIZE)) {
                throw err(peek(), "expected keyword SIZE after PAGE, got '" + peek().text() + "'");
            }
            // #60：SIZE 0 合法（空结果），页大小为 0 即一页不返回任何行
            size = parseBoundedInt(0, "size");
        } else if (matchKeyword(TokenType.SIZE)) {
            size = parseBoundedInt(0, "size");
        } else if (matchKeyword(TokenType.LIMIT)) {
            // P21 方言分页 + #22 行偏移语义：LIMIT n [OFFSET m] / MySQL LIMIT m, n（m=行偏移）。
            // 首数可能是 size（LIMIT n）或行偏移 m（MySQL LIMIT m, n）——按首数后是否为逗号区分。
            if (peek().type() == TokenType.NUMBER && peek(1).type() == TokenType.COMMA) {
                offset = parseBoundedInt(0, "offset"); // LIMIT m, n：m=行偏移
                expect(TokenType.COMMA, "expected ',' after offset in LIMIT m, n");
                size = parseBoundedInt(0, "limit");
            } else {
                // #60：LIMIT 0 合法（空结果，对齐 MySQL）
                size = parseBoundedInt(0, "limit");
                if (matchKeyword(TokenType.OFFSET)) {
                    offset = parseBoundedInt(0, "offset");
                } else {
                    offset = 0;
                }
            }
        }
        return new SelectStmt(distinct, items, tables, joins, where, groupBy, having, orderBy, page, size, offset);
    }

    /** F2 顶层集合运算：{@code SELECT ... [UNION [ALL] SELECT ...]*}；无 UNION 返回单 SELECT。 */
    private Statement parseSelectOrUnion() {
        Statement left = parseSelect();
        if (!checkKeyword(TokenType.UNION)) {
            return left;
        }
        while (matchKeyword(TokenType.UNION)) {
            boolean all = matchKeyword(TokenType.ALL);
            Statement right = parseSelect();
            left = new UnionStmt(left, all, right);
        }
        return left;
    }

    /**
     * P31 WITH [RECURSIVE] CTE：{@code WITH [RECURSIVE] cte [(cols)] AS (SELECT [UNION [ALL] SELECT]), ... SELECT ...}。
     * 递归 CTE 体 = 锚点 SELECT + 可选 {@code UNION [ALL]} 递归 SELECT。
     */
    private WithStmt parseWith() {
        expectKeyword(TokenType.WITH);
        boolean recursive = matchKeyword(TokenType.RECURSIVE);
        List<WithStmt.Cte> ctes = new ArrayList<>();
        do {
            ctes.add(parseCte());
        } while (match(TokenType.COMMA));
        SelectStmt select = parseSelect();
        return new WithStmt(recursive, ctes, select);
    }

    /** 单个 CTE 定义：{@code name [(cols)] AS (SELECT [UNION [ALL] SELECT])}。 */
    private WithStmt.Cte parseCte() {
        String name = expectIdentifier();
        List<String> columns = new ArrayList<>();
        if (match(TokenType.LPAREN)) {
            do {
                columns.add(expectIdentifier());
            } while (match(TokenType.COMMA));
            expect(TokenType.RPAREN, "expected ')' after CTE column list");
        }
        expectKeyword(TokenType.AS);
        expect(TokenType.LPAREN, "expected '(' after AS");
        SelectStmt anchor = parseSelect();
        SelectStmt recursiveTerm = null;
        boolean unionAll = false;
        if (matchKeyword(TokenType.UNION)) {
            unionAll = matchKeyword(TokenType.ALL);
            recursiveTerm = parseSelect();
        }
        expect(TokenType.RPAREN, "missing ')' after CTE body");
        return new WithStmt.Cte(name, columns, anchor, recursiveTerm, unionAll);
    }

    // ==================== P31 窗口函数 ====================

    /**
     * OVER 窗口规格：{@code OVER ([PARTITION BY expr,...] [ORDER BY item,...] [ROWS|RANGE frame])}。
     * 调用方已消费 OVER。
     */
    private WindowSpec parseWindowSpec() {
        expect(TokenType.LPAREN, "expected '(' after OVER");
        List<Expression> partitionBy = new ArrayList<>();
        List<SelectStmt.OrderItem> orderBy = new ArrayList<>();
        WindowSpec.Frame frame = null;
        while (true) {
            if (matchKeyword(TokenType.PARTITION)) {
                expectKeyword(TokenType.BY);
                do {
                    partitionBy.add(parseExpr());
                } while (match(TokenType.COMMA));
            } else if (matchKeyword(TokenType.ORDER)) {
                expectKeyword(TokenType.BY);
                do {
                    Expression e = parseExpr();
                    boolean desc = false;
                    if (matchKeyword(TokenType.ASC)) {
                        desc = false;
                    } else if (matchKeyword(TokenType.DESC)) {
                        desc = true;
                    }
                    orderBy.add(new SelectStmt.OrderItem(e, desc));
                } while (match(TokenType.COMMA));
            } else if (check(TokenType.ROWS) || check(TokenType.RANGE)) {
                frame = parseFrame();
            } else {
                break;
            }
        }
        expect(TokenType.RPAREN, "missing ')' after window specification");
        return new WindowSpec(partitionBy, orderBy, frame);
    }

    /** 帧：{@code ROWS|RANGE [BETWEEN bound AND bound | bound]}。 */
    private WindowSpec.Frame parseFrame() {
        boolean rows = matchKeyword(TokenType.ROWS);
        if (!rows) {
            expectKeyword(TokenType.RANGE);
        }
        WindowSpec.Frame.Unit unit = rows
                ? WindowSpec.Frame.Unit.ROWS : WindowSpec.Frame.Unit.RANGE;
        if (matchKeyword(TokenType.BETWEEN)) {
            WindowSpec.Frame.Bound start = parseFrameBound();
            expectKeyword(TokenType.AND);
            WindowSpec.Frame.Bound end = parseFrameBound();
            return new WindowSpec.Frame(unit, start, end);
        }
        // 单边界简写：结束默认为 CURRENT ROW（执行期归一化）
        return new WindowSpec.Frame(unit, parseFrameBound(), null);
    }

    /** 帧边界：{@code UNBOUNDED PRECEDING|FOLLOWING | CURRENT ROW | n PRECEDING|FOLLOWING}。 */
    private WindowSpec.Frame.Bound parseFrameBound() {
        if (matchKeyword(TokenType.UNBOUNDED)) {
            if (matchKeyword(TokenType.PRECEDING)) {
                return new WindowSpec.Frame.Bound(
                        WindowSpec.Frame.BoundType.UNBOUNDED_PRECEDING, 0);
            }
            expectKeyword(TokenType.FOLLOWING);
            return new WindowSpec.Frame.Bound(
                    WindowSpec.Frame.BoundType.UNBOUNDED_FOLLOWING, 0);
        }
        if (matchKeyword(TokenType.CURRENT)) {
            matchIdentifier("ROW"); // CURRENT ROW（ROW 非保留字）
            return new WindowSpec.Frame.Bound(
                    WindowSpec.Frame.BoundType.CURRENT_ROW, 0);
        }
        if (peek().type() == TokenType.NUMBER) {
            long n = parseBoundedInt(0, "frame offset");
            if (matchKeyword(TokenType.PRECEDING)) {
                return new WindowSpec.Frame.Bound(
                        WindowSpec.Frame.BoundType.N_PRECEDING, n);
            }
            expectKeyword(TokenType.FOLLOWING);
            return new WindowSpec.Frame.Bound(
                    WindowSpec.Frame.BoundType.N_FOLLOWING, n);
        }
        throw err(peek(), "expected frame bound (UNBOUNDED/CURRENT ROW/n PRECEDING/n FOLLOWING), got '"
                + peek().text() + "'");
    }

    /** EXPLAIN SELECT ...：解析并包装被解释的 SELECT（P17）。 */
    private Statement parseExplain() {
        expect(TokenType.EXPLAIN);
        return new ExplainStmt(parseSelect());
    }

    // ==================== P20 备份/恢复 ====================

    /** BACKUP DATABASE [INCREMENTAL] TO 'dir'。 */
    private BackupStmt parseBackup() {
        expectKeyword(TokenType.BACKUP);
        expectKeyword(TokenType.DATABASE);
        boolean incremental = matchKeyword(TokenType.INCREMENTAL);
        expectKeyword(TokenType.TO);
        return new BackupStmt(incremental, expectString());
    }

    /** RESTORE DATABASE FROM 'backupDir' INTO 'targetDir' [TO LSN n | TO TIME 'ts']。 */
    private RestoreStmt parseRestore() {
        expectKeyword(TokenType.RESTORE);
        expectKeyword(TokenType.DATABASE);
        expectKeyword(TokenType.FROM);
        String backupDir = expectString();
        expectKeyword(TokenType.INTO);
        String targetDir = expectString();
        long targetLsn = 0;
        long targetTs = 0;
        if (matchKeyword(TokenType.TO)) {
            if (matchKeyword(TokenType.LSN)) {
                targetLsn = parseLongLiteral();
            } else {
                expectKeyword(TokenType.TIME);
                targetTs = parseTimeMillis(expectString());
            }
        }
        return new RestoreStmt(backupDir, targetDir, targetLsn, targetTs);
    }

    /** FLASHBACK TABLE t TO BEFORE LSN n | TO BEFORE TIME 'ts'。 */
    private FlashbackStmt parseFlashback() {
        expectKeyword(TokenType.FLASHBACK);
        expectKeyword(TokenType.TABLE);
        String table = expectIdentifier();
        expectKeyword(TokenType.TO);
        expectKeyword(TokenType.BEFORE);
        if (matchKeyword(TokenType.LSN)) {
            return new FlashbackStmt(table, parseLongLiteral(), 0);
        }
        expectKeyword(TokenType.TIME);
        return new FlashbackStmt(table, 0, parseTimeMillis(expectString()));
    }

    /** PURGE BINLOG TO LSN n | PURGE BINLOG BEFORE TIME 'ts'。 */
    private PurgeBinlogStmt parsePurgeBinlog() {
        expectKeyword(TokenType.PURGE);
        expectKeyword(TokenType.BINLOG);
        if (matchKeyword(TokenType.TO)) {
            expectKeyword(TokenType.LSN);
            return new PurgeBinlogStmt(parseLongLiteral(), 0);
        }
        expectKeyword(TokenType.BEFORE);
        expectKeyword(TokenType.TIME);
        return new PurgeBinlogStmt(0, parseTimeMillis(expectString()));
    }

    /** 字符串字面量（去引号后文本）。 */
    private String expectString() {
        Token t = peek();
        if (t.type() != TokenType.STRING) {
            throw err(t, "expected string literal, got '" + t.text() + "'");
        }
        advance();
        return t.text();
    }

    /** 解析时间字面量 {@code 'yyyy-MM-dd HH:mm:ss'} 为 epoch 毫秒（本地时区）。 */
    private long parseTimeMillis(String text) {
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        fmt.setLenient(false);
        try {
            return fmt.parse(text).getTime();
        } catch (java.text.ParseException e) {
            throw err(peek(), "invalid time literal (expected 'yyyy-MM-dd HH:mm:ss'): '" + text + "'");
        }
    }

    /** 表源：{@code name [AS] alias} 或 F2 派生表 {@code (SELECT ...) [AS] alias}（parseSelect 自身消费 SELECT）。P28 支持 db.table 限定。 */
    private SelectStmt.TableSource parseTableSource() {
        if (match(TokenType.LPAREN)) {
            SelectStmt sub = parseSelect();
            expect(TokenType.RPAREN, "missing ')' after derived table");
            String alias = parseAlias();
            if (alias == null) {
                throw err(peek(), "every derived table must have its own alias");
            }
            return new SelectStmt.TableSource(sub, alias);
        }
        String table = parseTableName();
        return new SelectStmt.TableSource(table, parseAlias());
    }

    /**
     * 表名（P28 多库）：{@code ident | db.ident}（限定名返回 {@code "db.table"}，两段均原样
     * 保留大小写，由 Executor 按库路由时归一化）。兼容反引号转义标识符。
     */
    private String parseTableName() {
        String first = expectIdentifier();
        if (match(TokenType.DOT)) {
            return first + "." + expectIdentifier();
        }
        return first;
    }

    /** P28：{@code 'user' [@ 'host']} → {@code [user, host]}；host 缺省为 null（= 任意主机 %）。 */
    private String[] parseUserHost() {
        String name = expectString();
        String host = null;
        if (match(TokenType.AT)) {
            Token ht = peek();
            if (ht.type() != TokenType.STRING) {
                throw err(ht, "expected host string after '@', got '" + ht.text() + "'");
            }
            advance();
            host = ht.text();
        }
        return new String[]{name, host};
    }

    /** 别名：{@code AS ident | ident}，均缺失返回 null（关键字不会被当别名）。 */
    private String parseAlias() {
        if (matchKeyword(TokenType.AS)) {
            return expectIdentifier();
        }
        if (peek().type() == TokenType.IDENTIFIER) {
            return advance().text();
        }
        return null;
    }

    /** 投影项：表达式 [AS 别名 | 裸别名]。 */
    private SelectStmt.SelectItem parseSelectItem() {
        Expression e = parseExpr();
        String alias = null;
        if (matchKeyword(TokenType.AS)) {
            alias = expectIdentifier();
        } else if (peek().type() == TokenType.IDENTIFIER) {
            alias = advance().text();
        }
        return new SelectStmt.SelectItem(e, alias);
    }

    // ==================== INSERT ====================

    private InsertStmt parseInsert() {
        expect(TokenType.INSERT);
        expectKeyword(TokenType.INTO);
        String table = parseTableName();

        List<String> columns = new ArrayList<>();
        if (match(TokenType.LPAREN)) {
            do {
                columns.add(expectIdentifier());
            } while (match(TokenType.COMMA));
            expect(TokenType.RPAREN);
        }

        expectKeyword(TokenType.VALUES);
        List<List<Expression>> rows = new ArrayList<>();
        do {
            expect(TokenType.LPAREN);
            List<Expression> row = new ArrayList<>();
            if (!check(TokenType.RPAREN)) {
                do {
                    row.add(parseExpr());
                } while (match(TokenType.COMMA));
            }
            expect(TokenType.RPAREN);
            rows.add(row);
        } while (match(TokenType.COMMA));
        return new InsertStmt(table, columns, rows);
    }

    // ==================== UPDATE ====================

    private UpdateStmt parseUpdate() {
        expect(TokenType.UPDATE);
        String table = parseTableName();
        expectKeyword(TokenType.SET);

        List<UpdateStmt.Assignment> assignments = new ArrayList<>();
        do {
            String column = expectIdentifier();
            expect(TokenType.EQ, "expected '=' in SET clause");
            assignments.add(new UpdateStmt.Assignment(column, parseExpr()));
        } while (match(TokenType.COMMA));

        Expression where = null;
        if (matchKeyword(TokenType.WHERE)) {
            where = parseExpr();
        }
        return new UpdateStmt(table, assignments, where);
    }

    // ==================== DELETE ====================

    private DeleteStmt parseDelete() {
        expect(TokenType.DELETE);
        expectKeyword(TokenType.FROM);
        String table = parseTableName();
        Expression where = null;
        if (matchKeyword(TokenType.WHERE)) {
            where = parseExpr();
        }
        return new DeleteStmt(table, where);
    }

    // ==================== CREATE TABLE ====================

    private CreateTableStmt parseCreateTable() {
        expect(TokenType.CREATE);
        expectKeyword(TokenType.TABLE);
        String table = parseTableName();
        expect(TokenType.LPAREN);

        List<CreateTableStmt.ColumnDef> columns = new ArrayList<>();
        String tablePrimaryKey = null;
        List<List<String>> uniqueKeys = null; // P26：表级 UNIQUE (col...)
        List<ForeignKeyDef> foreignKeys = null; // P26：外键
        do {
            if (matchKeyword(TokenType.PRIMARY)) {
                expectKeyword(TokenType.KEY);
                expect(TokenType.LPAREN);
                tablePrimaryKey = expectIdentifier();
                expect(TokenType.RPAREN);
            } else if (matchKeyword(TokenType.UNIQUE)) {
                // UNIQUE [KEY] (col...)
                matchKeyword(TokenType.KEY);
                expect(TokenType.LPAREN);
                List<String> cols = parseIdentifierList();
                expect(TokenType.RPAREN);
                if (uniqueKeys == null) {
                    uniqueKeys = new ArrayList<>();
                }
                uniqueKeys.add(cols);
            } else if (matchKeyword(TokenType.FOREIGN)) {
                expectKeyword(TokenType.KEY);
                expect(TokenType.LPAREN);
                List<String> childCols = parseIdentifierList();
                expect(TokenType.RPAREN);
                expectKeyword(TokenType.REFERENCES);
                String refTable = expectIdentifier();
                expect(TokenType.LPAREN);
                List<String> refCols = parseIdentifierList();
                expect(TokenType.RPAREN);
                FkAction onDelete = FkAction.RESTRICT;
                FkAction onUpdate = FkAction.RESTRICT;
                while (matchKeyword(TokenType.ON)) {
                    if (matchKeyword(TokenType.DELETE)) {
                        onDelete = parseFkAction();
                    } else if (matchKeyword(TokenType.UPDATE)) {
                        onUpdate = parseFkAction();
                    } else {
                        throw err(peek(), "expected DELETE/UPDATE after ON, got '" + peek().text() + "'");
                    }
                }
                if (foreignKeys == null) {
                    foreignKeys = new ArrayList<>();
                }
                foreignKeys.add(new ForeignKeyDef(childCols, refTable, refCols, onDelete, onUpdate));
            } else {
                columns.add(parseColumnDef());
            }
        } while (match(TokenType.COMMA));
        expect(TokenType.RPAREN);
        // 表级默认字符集/排序规则：DEFAULT CHARSET[=]cs / [DEFAULT] COLLATE[=]col（P14，低优先）
        // COLLATE 可省略 DEFAULT 前缀（MySQL 允许 DEFAULT CHARSET=cs COLLATE=col 连写）。
        // P24：ENGINE=name（mix 模式按表路由）；P26：PARTITION BY TYPE(col) PARTITIONS n。
        String defCharset = null;
        String defCollation = null;
        String tableEngine = null;
        PartitionDef partition = null;
        // P18：SHARD BY <col> SHARDS <n>（分片键须为主键列，分片数 ≥2）
        String shardBy = null;
        int shardCount = 0;
        // P34：通用表选项（RETENTION n / DOWNSAMPLE n，时序引擎 tsdb 消费；其它引擎忽略）
        Map<String, String> options = null;
        while (true) {
            boolean hadDefault = matchKeyword(TokenType.DEFAULT);
            if (matchKeyword(TokenType.CHARSET)) {
                match(TokenType.EQ); // '=' 可选
                defCharset = expectIdentifier();
            } else if (matchKeyword(TokenType.COLLATE)) {
                match(TokenType.EQ);
                defCollation = expectCollationName();
            } else if (matchIdentifier("ENGINE")) {
                match(TokenType.EQ); // '=' 可选
                tableEngine = expectIdentifier();
            } else if (matchKeyword(TokenType.PARTITION)) {
                expectKeyword(TokenType.BY);
                PartitionDef.Type type;
                if (matchKeyword(TokenType.RANGE)) {
                    type = PartitionDef.Type.RANGE;
                } else if (matchKeyword(TokenType.LIST)) {
                    type = PartitionDef.Type.LIST;
                } else if (matchKeyword(TokenType.HASH)) {
                    type = PartitionDef.Type.HASH;
                } else if (matchKeyword(TokenType.KEY)) {
                    type = PartitionDef.Type.KEY;
                } else {
                    throw err(peek(), "expected RANGE/LIST/HASH/KEY after PARTITION BY, got '" + peek().text() + "'");
                }
                expect(TokenType.LPAREN, "expected '(' after partition type");
                String col = expectIdentifier();
                expect(TokenType.RPAREN);
                if (!matchIdentifier("PARTITIONS")) {
                    throw err(peek(), "expected PARTITIONS, got '" + peek().text() + "'");
                }
                int n = parseBoundedInt(1, "partitions");
                partition = new PartitionDef(type, col, n);
            } else if (matchIdentifier("SHARD")) {
                expectKeyword(TokenType.BY);
                shardBy = expectIdentifier();
                if (!matchIdentifier("SHARDS")) {
                    throw err(peek(), "expected SHARDS, got '" + peek().text() + "'");
                }
                shardCount = parseBoundedInt(1, "shards");
            } else if (matchIdentifier("RETENTION")) {
                match(TokenType.EQ); // '=' 可选
                if (options == null) {
                    options = new LinkedHashMap<>();
                }
                options.put("retention", Long.toString(parseLongLiteral()));
            } else if (matchIdentifier("DOWNSAMPLE")) {
                match(TokenType.EQ); // '=' 可选
                if (options == null) {
                    options = new LinkedHashMap<>();
                }
                options.put("downsample", Long.toString(parseLongLiteral()));
            } else if (hadDefault) {
                throw err(peek(), "expected CHARSET or COLLATE after DEFAULT, got '" + peek().text() + "'");
            } else {
                break;
            }
        }
        return new CreateTableStmt(table, columns, tablePrimaryKey, defCharset, defCollation,
                tableEngine, uniqueKeys, foreignKeys, partition, shardBy, shardCount, options);
    }

    /** 逗号分隔标识符列表（至少一项）。 */
    private List<String> parseIdentifierList() {
        List<String> out = new ArrayList<>();
        out.add(expectIdentifier());
        while (match(TokenType.COMMA)) {
            out.add(expectIdentifier());
        }
        return out;
    }

    /** 外键级联动作：CASCADE / SET NULL / RESTRICT。 */
    private FkAction parseFkAction() {
        if (matchKeyword(TokenType.CASCADE)) {
            return FkAction.CASCADE;
        }
        if (matchKeyword(TokenType.SET)) {
            expectKeyword(TokenType.NULL);
            return FkAction.SET_NULL;
        }
        if (matchKeyword(TokenType.RESTRICT)) {
            return FkAction.RESTRICT;
        }
        throw err(peek(), "expected CASCADE/SET NULL/RESTRICT, got '" + peek().text() + "'");
    }

    /** 列定义：name TYPE [VARCHAR(n)] [CHARACTER SET cs | CHARSET cs] [COLLATE col] [NOT NULL] [PRIMARY KEY]。 */
    private CreateTableStmt.ColumnDef parseColumnDef() {
        String name = expectIdentifier();
        DataType type = parseColumnType();
        Integer length = null;
        if ((type == DataType.VARCHAR || type == DataType.VARBINARY) && match(TokenType.LPAREN)) {
            length = parseBoundedInt(1, "length");
            expect(TokenType.RPAREN);
        }
        boolean notNull = false;
        boolean primaryKey = false;
        String charset = null;
        String collation = null;
        boolean autoIncrement = false;
        boolean unique = false; // P26：列级 UNIQUE
        while (true) {
            if (matchKeyword(TokenType.CHARACTER)) {
                expectKeyword(TokenType.SET);
                charset = expectIdentifier();
            } else if (matchKeyword(TokenType.CHARSET)) {
                charset = expectIdentifier();
            } else if (matchKeyword(TokenType.COLLATE)) {
                collation = expectCollationName();
            } else if (matchKeyword(TokenType.NOT)) {
                expectKeyword(TokenType.NULL);
                notNull = true;
            } else if (matchKeyword(TokenType.NULL)) {
                // 显式可空：默认即可
            } else if (matchKeyword(TokenType.PRIMARY)) {
                expectKeyword(TokenType.KEY);
                primaryKey = true;
            } else if (matchIdentifier("AUTO_INCREMENT")) {
                autoIncrement = true;
            } else if (matchKeyword(TokenType.UNIQUE)) {
                matchKeyword(TokenType.KEY); // UNIQUE [KEY]
                unique = true;
            } else {
                break;
            }
        }
        return new CreateTableStmt.ColumnDef(name, type, length, notNull, primaryKey,
                charset, collation, autoIncrement, unique);
    }

    private DataType parseColumnType() {
        Token t = peek();
        switch (t.type()) {
            case INT:
                advance();
                return DataType.INT;
            case BIGINT:
                advance();
                return DataType.BIGINT;
            case FLOAT:
                advance();
                return DataType.FLOAT;
            case DOUBLE:
                advance();
                return DataType.DOUBLE;
            case VARCHAR:
                advance();
                return DataType.VARCHAR;
            case VARBINARY:
                advance();
                return DataType.VARBINARY;
            default:
                throw err(t, "expected column type (INT/BIGINT/FLOAT/DOUBLE/VARCHAR/VARBINARY), got '" + t.text() + "'");
        }
    }

    // ==================== 表达式（优先级） ====================

    private Expression parseExpr() {
        // #37 F3：嵌套深度上限（括号/函数参数/CASE/子查询表达式均经此递归入口）
        if (++exprDepth > MAX_EXPR_DEPTH) {
            throw err(peek(), "expression nesting too deep (max " + MAX_EXPR_DEPTH + ")");
        }
        try {
            return parseOr();
        } finally {
            exprDepth--;
        }
    }

    /** #41：自递归表达式路径（一元 +/-、NOT 链）的深度计数，防 StackOverflowError（配套 finally 递减）。 */
    private void guardExprDepth() {
        if (++exprDepth > MAX_EXPR_DEPTH) {
            exprDepth--;
            throw err(peek(), "expression nesting too deep (max " + MAX_EXPR_DEPTH + ")");
        }
    }

    private Expression parseOr() {
        Expression left = parseAnd();
        while (matchKeyword(TokenType.OR)) {
            left = new BinaryExpr(TokenType.OR, left, parseAnd());
        }
        return left;
    }

    private Expression parseAnd() {
        Expression left = parseNot();
        while (matchKeyword(TokenType.AND)) {
            left = new BinaryExpr(TokenType.AND, left, parseNot());
        }
        return left;
    }

    private Expression parseNot() {
        if (matchKeyword(TokenType.NOT)) {
            // #41：NOT 链自递归不走 parseExpr 的深度守卫，须在此计数防 StackOverflowError
            guardExprDepth();
            try {
                return new UnaryExpr(TokenType.NOT, parseNot());
            } finally {
                exprDepth--;
            }
        }
        return parseComparison();
    }

    /** 比较：单个比较（不支持链接，如 a &lt; b &lt; c），外加 LIKE/NOT LIKE（P14）、postgres ILIKE（P21）、
     *  F2 的 BETWEEN/NOT BETWEEN、IN/NOT IN、IS [NOT] NULL/TRUE/FALSE。 */
    private Expression parseComparison() {
        Expression left = parseAdditive();
        TokenType op = peek().type();
        if (op.isComparison()) {
            advance();
            return new BinaryExpr(op, left, parseAdditive());
        }
        if (op == TokenType.LIKE) {
            advance();
            return new LikeExpr(left, parseAdditive(), false, false);
        }
        if (op == TokenType.NOT && peek(1).type() == TokenType.LIKE) {
            advance(); // NOT
            advance(); // LIKE
            return new LikeExpr(left, parseAdditive(), true, false);
        }
        // postgres 方言：ILIKE / NOT ILIKE（大小写不敏感）
        if (dialect == Dialect.POSTGRES && op == TokenType.IDENTIFIER
                && peek().text().equalsIgnoreCase("ILIKE")) {
            advance();
            return new LikeExpr(left, parseAdditive(), false, true);
        }
        if (dialect == Dialect.POSTGRES && op == TokenType.NOT
                && peek(1).type() == TokenType.IDENTIFIER
                && peek(1).text().equalsIgnoreCase("ILIKE")) {
            advance(); // NOT
            advance(); // ILIKE
            return new LikeExpr(left, parseAdditive(), true, true);
        }
        // F2：x BETWEEN a AND b / x NOT BETWEEN a AND b（AND 是 BETWEEN 一部分，a/b 在加减层解析）
        if (op == TokenType.BETWEEN) {
            advance();
            Expression lo = parseAdditive();
            expectKeyword(TokenType.AND);
            return new BetweenExpr(left, lo, parseAdditive(), false);
        }
        if (op == TokenType.NOT && peek(1).type() == TokenType.BETWEEN) {
            advance(); // NOT
            advance(); // BETWEEN
            Expression lo = parseAdditive();
            expectKeyword(TokenType.AND);
            return new BetweenExpr(left, lo, parseAdditive(), true);
        }
        // F2：x [NOT] IN (list | SELECT ...)
        if (op == TokenType.IN) {
            advance();
            return parseIn(left, false);
        }
        if (op == TokenType.NOT && peek(1).type() == TokenType.IN) {
            advance(); // NOT
            advance(); // IN
            return parseIn(left, true);
        }
        // F2：x IS [NOT] NULL / TRUE / FALSE
        if (op == TokenType.IS) {
            advance(); // IS
            boolean negated = matchKeyword(TokenType.NOT);
            if (matchKeyword(TokenType.NULL)) {
                return new IsExpr(left, IsExpr.Kind.NULL, negated);
            }
            if (matchKeyword(TokenType.TRUE)) {
                return new IsExpr(left, IsExpr.Kind.TRUE, negated);
            }
            if (matchKeyword(TokenType.FALSE)) {
                return new IsExpr(left, IsExpr.Kind.FALSE, negated);
            }
            throw err(peek(), "expected NULL, TRUE or FALSE after IS, got '" + peek().text() + "'");
        }
        return left;
    }

    /** F2 解析 {@code IN (expr, ...)} 或 {@code IN (SELECT ...)} 值表/子查询。 */
    private Expression parseIn(Expression left, boolean negated) {
        expect(TokenType.LPAREN, "expected '(' after IN");
        if (checkKeyword(TokenType.SELECT)) {
            SelectStmt sub = parseSelect();
            expect(TokenType.RPAREN, "missing ')' after IN subquery");
            return new InExpr(left, sub, negated);
        }
        List<Expression> list = new ArrayList<>();
        do {
            list.add(parseExpr());
        } while (match(TokenType.COMMA));
        expect(TokenType.RPAREN, "missing ')' after IN list");
        return new InExpr(left, list, negated);
    }

    /** 加减：普通加减；postgres 方言叠加 ||（字符串拼接）运算符。 */
    private Expression parseAdditive() {
        Expression left = parseMultiplicative();
        while (peek().type() == TokenType.PLUS || peek().type() == TokenType.MINUS
                || (dialect == Dialect.POSTGRES && peek().type() == TokenType.CONCAT)) {
            TokenType op = advance().type();
            left = new BinaryExpr(op, left, parseMultiplicative());
        }
        return left;
    }

    private Expression parseMultiplicative() {
        Expression left = parseUnary();
        while (peek().type() == TokenType.STAR || peek().type() == TokenType.SLASH) {
            TokenType op = advance().type();
            left = new BinaryExpr(op, left, parseUnary());
        }
        return left;
    }

    private Expression parseUnary() {
        TokenType t = peek().type();
        if (t == TokenType.PLUS || t == TokenType.MINUS) {
            advance();
            // #41：+/- 链自递归不走 parseExpr 的深度守卫，须在此计数防 StackOverflowError
            guardExprDepth();
            try {
                return new UnaryExpr(t, parseUnary());
            } finally {
                exprDepth--;
            }
        }
        Expression e = parsePrimary();
        // P21 postgres 方言：expr::type 强转（优先级最高，作用于主元）
        if (dialect == Dialect.POSTGRES && check(TokenType.COLONCOLON)) {
            advance();
            DataType ctype = parseColumnType();
            Integer clen = null;
            if ((ctype == DataType.VARCHAR || ctype == DataType.VARBINARY) && match(TokenType.LPAREN)) {
                clen = parseBoundedInt(1, "length");
                expect(TokenType.RPAREN);
            }
            e = new CastExpr(e, ctype, clen, null);
        }
        return e;
    }

    /**
     * 解析数值字面量（#24 B5/#38）：整数溢出 Long、浮点溢出 Double（parseDouble 返回 Infinity）
     * 或畸形时抛 PARSE_ERROR（"…out of range"），不抛裸 NumberFormatException、不产生 Infinity 字面量
     * （旧实现经 {@code LiteralExpr.number} 泄漏为 INTERNAL_ERROR）。
     */
    private static Expression parseNumberLiteral(Token t) {
        String text = t.text();
        if (text.indexOf('.') >= 0 || text.indexOf('e') >= 0 || text.indexOf('E') >= 0) {
            double d;
            try {
                d = Double.parseDouble(text);
            } catch (NumberFormatException e) {
                throw new SqlParseException("invalid floating-point literal: " + text, t.line(), t.col());
            }
            if (Double.isInfinite(d) || Double.isNaN(d)) {
                throw new SqlParseException("floating-point out of range: " + text, t.line(), t.col());
            }
            return LiteralExpr.doubleValue(d);
        }
        try {
            return LiteralExpr.intValue(Long.parseLong(text));
        } catch (NumberFormatException e) {
            throw new SqlParseException("integer out of range: " + text, t.line(), t.col());
        }
    }

    private Expression parsePrimary() {
        Token t = advance();
        switch (t.type()) {
            case NUMBER:
                return parseNumberLiteral(t);
            case STRING:
                return LiteralExpr.string(t.text());
            case TRUE:
                return LiteralExpr.bool(true);
            case FALSE:
                return LiteralExpr.bool(false);
            case NULL:
                return LiteralExpr.nullValue();
            case NEXT: {
                // NEXT VALUE FOR s
                expectKeyword(TokenType.VALUE);
                expectKeyword(TokenType.FOR);
                return new NextValueForExpr(expectIdentifier());
            }
            case IDENTIFIER: {
                String name = t.text();
                if (check(TokenType.DOT)) {
                    advance();
                    if (match(TokenType.STAR)) {
                        return new StarExpr(name); // t.*
                    }
                    String second = expectIdentifier();
                    // P28：db.table 限定（三段的 db.table.col / db.t.*）
                    if (check(TokenType.DOT)) {
                        advance();
                        if (match(TokenType.STAR)) {
                            return new StarExpr(name + "." + second); // db.t.*
                        }
                        return new ColumnRefExpr(name + "." + second, expectIdentifier()); // db.t.col
                    }
                    return new ColumnRefExpr(name, second);
                }
                if (check(TokenType.LPAREN)) {
                    return parseFunction(name); // 调用方已消费 IDENTIFIER
                }
                return new ColumnRefExpr(null, name);
            }
            case CURRENT_USER:
                // P28：CURRENT_USER() 与裸 CURRENT_USER 等价（返回 'user'@'host'）
                if (check(TokenType.LPAREN)) {
                    return parseFunction(t.text());
                }
                return new FuncCallExpr(t.text(), Collections.<Expression>emptyList());
            case DATABASE:
            case SCHEMA:
                // P28：DATABASE()/SCHEMA() 返回当前库名（SCHEMA 是 DATABASE 的别名；仅 '(' 时按函数调用）
                if (check(TokenType.LPAREN)) {
                    return parseFunction(t.text());
                }
                throw err(t, "unexpected token in expression: '" + t.text() + "'");
            case STAR:
                return new StarExpr();
            case LPAREN: {
                Expression e = parseExpr();
                expect(TokenType.RPAREN, "missing ')' in expression");
                return e;
            }
            case CONVERT: {
                // CONVERT(expr USING charset)
                expect(TokenType.LPAREN, "expected '(' after CONVERT");
                Expression src = parseExpr();
                expectKeyword(TokenType.USING);
                String cs = expectIdentifier();
                expect(TokenType.RPAREN, "missing ')' after CONVERT");
                return new ConvertExpr(src, cs);
            }
            case CAST: {
                // CAST(expr AS type[(n)] [CHARACTER SET cs])
                expect(TokenType.LPAREN, "expected '(' after CAST");
                Expression src = parseExpr();
                expectKeyword(TokenType.AS);
                DataType ctype = parseColumnType();
                Integer clen = null;
                if ((ctype == DataType.VARCHAR || ctype == DataType.VARBINARY) && match(TokenType.LPAREN)) {
                    clen = parseBoundedInt(1, "length");
                    expect(TokenType.RPAREN);
                }
                String ccs = null;
                if (matchKeyword(TokenType.CHARACTER)) {
                    expectKeyword(TokenType.SET);
                    ccs = expectIdentifier();
                } else if (matchKeyword(TokenType.CHARSET)) {
                    ccs = expectIdentifier();
                }
                expect(TokenType.RPAREN, "missing ')' after CAST");
                return new CastExpr(src, ctype, clen, ccs);
            }
            case CASE:
                return parseCaseExpr();
            case EXISTS: {
                // F2：EXISTS (SELECT ...)（子查询可在表达式任意主元位置）
                expect(TokenType.LPAREN, "expected '(' after EXISTS");
                SelectStmt sub = parseSelect();
                expect(TokenType.RPAREN, "missing ')' after EXISTS subquery");
                return new ExistsExpr(sub);
            }
            default:
                // P31：关键字也可作函数名（DAY()/HOUR()/MINUTE()/SECOND() 等），后随 '(' 时按函数调用
                if (t.type().ordinal() <= TokenType.VARBINARY.ordinal() && check(TokenType.LPAREN)) {
                    return parseFunction(t.text());
                }
                throw err(t, "unexpected token in expression: '" + t.text() + "'");
        }
    }

    /**
     * F2 CASE 表达式：{@code CASE [expr] WHEN expr THEN expr [WHEN ...] [ELSE expr] END}。
     * 简单形态（base 非空）把 base 与 WHEN 值比较；搜索形态（base 空）WHEN 即布尔条件。
     */
    private Expression parseCaseExpr() {
        Expression base = null;
        if (!checkKeyword(TokenType.WHEN)) {
            base = parseExpr();
        }
        List<CaseExpr.When> whens = new ArrayList<>();
        while (matchKeyword(TokenType.WHEN)) {
            Expression when = parseExpr();
            expectKeyword(TokenType.THEN);
            whens.add(new CaseExpr.When(when, parseExpr()));
        }
        if (whens.isEmpty()) {
            throw err(peek(), "CASE requires at least one WHEN clause");
        }
        Expression elseE = null;
        if (matchKeyword(TokenType.ELSE)) {
            elseE = parseExpr();
        }
        expectKeyword(TokenType.END);
        return new CaseExpr(base, whens, elseE);
    }

    /** 函数调用解析：调用方已消费函数名（IDENTIFIER 或关键字），此处消费 '(' 参数 ')' [OVER]。 */
    private Expression parseFunction(String name) {
        advance(); // '('
        List<Expression> args = new ArrayList<>();
        if (!check(TokenType.RPAREN)) {
            if (check(TokenType.STAR)) {
                advance();
                args.add(new StarExpr());
            } else {
                do {
                    args.add(parseExpr());
                } while (match(TokenType.COMMA));
            }
        }
        expect(TokenType.RPAREN, "missing ')' after function arguments");
        if (matchKeyword(TokenType.OVER)) {
            // P31 SQL99 窗口函数：func(args) OVER (window_spec)
            return new WindowCallExpr(name, args, parseWindowSpec());
        }
        return new FuncCallExpr(name, args);
    }

    // ==================== 基础工具 ====================

    private Token peek() {
        return tokens.get(Math.min(idx, tokens.size() - 1));
    }

    /** 前瞻 {@code ahead} 个 token（越界返回 EOF）。 */
    private Token peek(int ahead) {
        return tokens.get(Math.min(idx + ahead, tokens.size() - 1));
    }

    private Token advance() {
        Token t = peek();
        if (idx < tokens.size() - 1) {
            idx++;
        }
        return t;
    }

    private boolean check(TokenType type) {
        return peek().type() == type;
    }

    private boolean checkKeyword(TokenType keyword) {
        return peek().type() == keyword;
    }

    private boolean match(TokenType type) {
        if (check(type)) {
            advance();
            return true;
        }
        return false;
    }

    private boolean matchKeyword(TokenType keyword) {
        if (checkKeyword(keyword)) {
            advance();
            return true;
        }
        return false;
    }

    private void expect(TokenType type, String message) {
        if (!match(type)) {
            throw err(peek(), message);
        }
    }

    private void expect(TokenType type) {
        expect(type, "expected " + type + ", got '" + peek().text() + "'");
    }

    private void expectKeyword(TokenType keyword) {
        if (!matchKeyword(keyword)) {
            throw err(peek(), "expected keyword " + keyword + ", got '" + peek().text() + "'");
        }
    }

    private String expectIdentifier() {
        Token t = peek();
        if (t.type() != TokenType.IDENTIFIER) {
            throw err(t, "expected identifier, got '" + t.text() + "'");
        }
        advance();
        return t.text();
    }

    /**
     * collation 名：IDENTIFIER 或 IDENTIFIER '-' IDENTIFIER…
     * （locale 标签如 {@code locale_zh-CN} 含连字符，lexer 会切成 MINUS + IDENTIFIER）。
     */
    private String expectCollationName() {
        StringBuilder sb = new StringBuilder(expectIdentifier());
        while (match(TokenType.MINUS)) {
            sb.append('-').append(expectIdentifier());
        }
        return sb.toString();
    }

    /** 匹配指定文本的标识符（如 AUTO_INCREMENT / START / CYCLE，非保留字）；命中则消费返回 true。 */
    private boolean matchIdentifier(String text) {
        Token t = peek();
        if (t.type() == TokenType.IDENTIFIER && t.text().equalsIgnoreCase(text)) {
            advance();
            return true;
        }
        return false;
    }

    /** 解析整数 literal 为 long（允许前导负号；拒绝小数/指数/越界）。 */
    private long parseLongLiteral() {
        boolean negative = false;
        if (match(TokenType.MINUS)) {
            negative = true;
        }
        Token t = peek();
        if (t.type() != TokenType.NUMBER) {
            throw err(t, "expected integer, got '" + (negative ? "-" : "") + t.text() + "'");
        }
        String text = t.text();
        if (text.indexOf('.') >= 0 || text.indexOf('e') >= 0 || text.indexOf('E') >= 0) {
            throw err(t, "expected integer, got '" + (negative ? "-" : "") + text + "'");
        }
        advance();
        try {
            long v = Long.parseLong(text);
            return negative ? -v : v;
        } catch (NumberFormatException e) {
            throw err(t, "integer out of range: " + (negative ? "-" : "") + text);
        }
    }

    private void skipSemicolons() {
        while (match(TokenType.SEMICOLON)) {
            // 跳过
        }
    }

    /** 页码：非负整数（0 起始）或负数（-N = 倒数第 N 页，从后向前分页）。 */
    private int parsePage() {
        if (match(TokenType.MINUS)) {
            return -parseBoundedInt(1, "page");
        }
        return parseBoundedInt(0, "page");
    }

    /** 解析范围下限为 min 的整数 token（page 用 0 起始；size/limit 用 0——#60：SIZE/LIMIT 0 合法空结果）。 */
    private int parseBoundedInt(int min, String what) {
        Token t = peek();
        if (t.type() != TokenType.NUMBER) {
            throw err(t, "expected integer for " + what + ", got '" + t.text() + "'");
        }
        String text = t.text();
        if (text.indexOf('.') >= 0 || text.indexOf('e') >= 0 || text.indexOf('E') >= 0) {
            throw err(t, "expected integer for " + what + ", got '" + text + "'");
        }
        long v;
        try {
            v = Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw err(t, what + " out of range: " + text); // #38：超长整数不泄漏 NumberFormatException
        }
        if (v < min || v > Integer.MAX_VALUE) {
            throw err(t, what + " out of range: " + text);
        }
        advance();
        return (int) v;
    }

    private SqlParseException err(Token t, String message) {
        return new SqlParseException(message, t.line(), t.col());
    }
}
