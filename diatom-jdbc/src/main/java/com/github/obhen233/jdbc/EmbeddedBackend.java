package com.github.obhen233.jdbc;

import com.github.obhen233.engine.SessionScopedEngine;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowMvccEngine;
import com.github.obhen233.exec.Executor;
import com.github.obhen233.exec.QueryResult;
import com.github.obhen233.exec.SessionState;
import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.sql.SqlParseException;
import com.github.obhen233.txn.IsolationLevel;
import com.github.obhen233.type.Schema;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 嵌入式后端（P11，P38 多连接共享引擎）：连接指向数据目录的共享引擎实例。
 * <p>
 * 引擎与 Executor 经 {@link EmbeddedBackendManager} 按 (dbPath, engineName) 共享（引用计数），
 * 使上层连接池的多个连接看到同一份数据、不会各自建引擎导致数据分叉或文件竞争损坏。
 * 每个连接持有一个独立的会话事务状态（{@link SessionScopedEngine#newTransactionContext()}），
 * 执行 SQL 经 {@link SessionScopedEngine#runInSession} 临时绑定到当前线程，使 JDBC 连接上的
 * BEGIN/COMMIT/ROLLBACK 与其它连接天然隔离（与网络层 {@link com.github.obhen233.net.Session}
 * 同一机制）。对不支持会话隔离的引擎退化为共享默认上下文。
 * <p>
 * 仅本类引用 diatom-db-core 类型；thin 远程 jar 排除 core 后，只要 URL 走远程分支不实例化
 * 本类，Java 惰性类加载即不会触发对内核类的解析。
 */
final class EmbeddedBackend implements Backend {

    private final EmbeddedBackendManager.Lease lease;
    private final StorageEngine engine;
    private final Executor executor;
    @SuppressWarnings("unchecked")
    private final SessionScopedEngine<Object> scoped;   // null = 非会话隔离引擎
    private final Object sctx;                          // null = 非会话隔离引擎
    private final RowMvccEngine mvcc;                   // null = 非 row_mvcc 引擎（仅隔离级别 API）
    private final SessionState sessionState;    // P13 连接级会话状态（LOGIN 绑定用户/RLS/脱敏）
    private boolean closed;

    EmbeddedBackend(String dbPath, String engineName) throws SQLException {
        EmbeddedBackendManager.Lease lease = null;
        try {
            lease = EmbeddedBackendManager.acquire(dbPath, engineName);
            this.engine = lease.holder.engine;
            this.executor = lease.holder.executor;
            this.lease = lease;
            this.scoped = engine instanceof SessionScopedEngine
                    ? (SessionScopedEngine<Object>) engine : null;
            this.sctx = scoped == null ? null : scoped.newTransactionContext();
            this.mvcc = engine instanceof RowMvccEngine ? (RowMvccEngine) engine : null;
            this.sessionState = new SessionState();
        } catch (Exception e) {
            if (lease != null) {
                EmbeddedBackendManager.release(lease);
            }
            if (e instanceof SQLException) {
                throw (SQLException) e;
            }
            throw new SQLException("failed to open embedded diatom database: "
                    + (e.getMessage() == null ? e.toString() : e.getMessage()), e);
        }
    }

    @Override
    public JdbcResult executeRaw(String sql) throws SQLException {
        checkOpen();
        try {
            QueryResult r;
            if (scoped != null) {
                r = scoped.runInSession(sctx, () -> executor.runInSession(sessionState, () -> executor.execute(sql)));
            } else {
                r = executor.runInSession(sessionState, () -> executor.execute(sql));
            }
            return toResult(r);
        } catch (SqlParseException e) {
            throw new SQLException(e.getMessage() + " (line " + e.line() + ", col " + e.col() + ")",
                    e.errorCode().sqlstate(), e.getErrorCode(), e);
        } catch (SqlExecException e) {
            throw new SQLException(e.getMessage(), e.errorCode().sqlstate(), e.getErrorCode(), e);
        } catch (RuntimeException e) {
            int code = com.github.obhen233.type.errorcode.ErrorCodes.resolve(e);
            throw new SQLException(e.getMessage() == null ? e.toString() : e.getMessage(),
                    com.github.obhen233.type.errorcode.ErrorCodes.byCode(code).sqlstate(), code, e);
        }
    }

    @Override
    public JdbcResult listTables() throws SQLException {
        checkOpen();
        List<String> names = new ArrayList<>(engine.tableNames());
        Collections.sort(names);
        List<Object[]> rows = new ArrayList<>(names.size());
        for (String n : names) {
            rows.add(new Object[]{n});
        }
        return JdbcResult.query(Collections.singletonList("TABLE_NAME"),
                Collections.singletonList("VARCHAR"), rows);
    }

    @Override
    public List<Object[]> tableColumns(String table) throws SQLException {
        checkOpen();
        Schema s = engine.schema(table);
        if (s == null) {
            return Collections.emptyList();
        }
        List<Object[]> out = new ArrayList<>(s.columnCount());
        for (int i = 0; i < s.columnCount(); i++) {
            Schema.Column c = s.column(i);
            out.add(new Object[]{c.name(), c.type().name(), c.nullable(), i == s.primaryKeyIndex()});
        }
        return out;
    }

    @Override
    public boolean supportsAlterTable() {
        return engine.supportsAlterTable();
    }

    @Override
    public int transactionIsolation() {
        return mvcc != null ? Connection.TRANSACTION_REPEATABLE_READ : Connection.TRANSACTION_NONE;
    }

    @Override
    public void setTransactionIsolation(int level) throws SQLException {
        checkOpen();
        if (mvcc == null) {
            throw new SQLFeatureNotSupportedException(
                    "isolation level requires the row_mvcc engine");
        }
        IsolationLevel iso;
        switch (level) {
            case Connection.TRANSACTION_READ_COMMITTED:
                iso = IsolationLevel.READ_COMMITTED;
                break;
            case Connection.TRANSACTION_REPEATABLE_READ:
                iso = IsolationLevel.REPEATABLE_READ;
                break;
            default:
                throw new SQLFeatureNotSupportedException("unsupported isolation level: " + level);
        }
        mvcc.setIsolation(iso);
    }

    @Override
    public boolean isValid() throws SQLException {
        return !closed;
    }

    @Override
    public void setNetworkTimeout(int milliseconds) throws SQLException {
        checkOpen();
        // 嵌入式无网络通道，JDBC 规范允许抛 SQLFeatureNotSupportedException
        throw new SQLFeatureNotSupportedException("network timeout is not supported on embedded connections");
    }

    @Override
    public int getNetworkTimeout() throws SQLException {
        checkOpen();
        return 0; // 无网络通道，超时恒为 0
    }

    @Override
    public void close() throws SQLException {
        if (closed) {
            return;
        }
        closed = true;
        if (scoped != null) {
            scoped.rollbackSession(sctx); // best-effort：连接关闭时回滚未提交事务
        }
        // 引用计数：最后一个连接关闭时才真正关闭共享 Executor + 引擎（P38 多连接共享）
        EmbeddedBackendManager.release(lease);
    }

    private void checkOpen() throws SQLException {
        if (closed) {
            throw new SQLException("connection is closed");
        }
    }

    private static JdbcResult toResult(QueryResult r) {
        if (r.columns().isEmpty()) {
            return JdbcResult.ok(r.affectedRows(), r.message() == null ? "" : r.message());
        }
        List<Object[]> rows = new ArrayList<>(r.rows().size());
        for (Object[] row : r.rows()) {
            rows.add(row.clone());
        }
        return JdbcResult.query(r.columns(), r.types(), rows);
    }
}
