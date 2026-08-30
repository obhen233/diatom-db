package com.github.obhen233.jdbc;

import java.sql.Array;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLWarning;
import java.sql.SQLXML;
import java.sql.Savepoint;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.sql.Statement;
import java.sql.Struct;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * DiatomDB JDBC 连接（P11）：实现 {@link Connection}，把 java.sql 语义映射到
 * {@link Backend}（embedded/remote 双后端）。
 * <p>
 * 事务编排在连接层：autoCommit=false 时，第一条语句前惰性发送 {@code BEGIN}（JDBC 语义：
 * 关闭自动提交即进入事务），{@link #commit()}/{@link #rollback()} 发送对应语句；
 * autoCommit=true 时 DML 由 row_mvcc 引擎隐式自动提交。显式 BEGIN/COMMIT/ROLLBACK 语句
 * 透传给引擎并同步内部事务标记。
 */
public final class DiatomConnection implements Connection {

    private final String url;
    private final Backend backend;
    /** 连接字符集（P14）：远程经握手协商，嵌入式无线上编解码（仅文档标注）。 */
    private final Charset charset;
    /** P13 连接凭据：非空时首条语句前自动发送 {@code LOGIN 'user' PASSWORD 'pass'}。 */
    private final String userName;
    private final String password;

    private volatile boolean autoCommit = true;
    private volatile boolean inTx;          // JDBC 层感知的活动事务（autoCommit=false 时维护）
    private volatile boolean loginSent;     // P13 惰性 LOGIN 只发一次
    private volatile boolean closed;
    private volatile boolean readOnly;
    private volatile int holdability = ResultSet.HOLD_CURSORS_OVER_COMMIT;
    private volatile int isolation;
    private volatile String catalog;
    private volatile SQLWarning warnings;

    private final Set<DiatomStatement> openStatements = Collections.synchronizedSet(new HashSet<DiatomStatement>());

    DiatomConnection(String url, Backend backend) throws SQLException {
        this(url, backend, StandardCharsets.UTF_8);
    }

    /** 全参构造（P14）：连接字符集（embedded 下仅文档标注）。 */
    DiatomConnection(String url, Backend backend, Charset charset) throws SQLException {
        this(url, backend, charset, null, null);
    }

    /** 全参构造（P14 + P13）：连接字符集 + 认证凭据（null = 匿名）。 */
    DiatomConnection(String url, Backend backend, Charset charset, String userName, String password)
            throws SQLException {
        this.url = url;
        this.backend = backend;
        this.charset = charset != null ? charset : StandardCharsets.UTF_8;
        this.userName = userName;
        this.password = password == null ? "" : password;
        this.isolation = backend.transactionIsolation();
    }

    /** 连接字符集（P14；默认 UTF-8）。 */
    Charset charset() {
        return charset;
    }

    // ==================== 内部：语句执行入口 ====================

    /** 执行一条 SQL（含 autoCommit=false 的惰性 BEGIN 编排）；供 DiatomStatement 调用。 */
    JdbcResult execute(String sql) throws SQLException {
        checkOpen();
        String t = sql.trim();
        if (!loginSent && needsLogin(t)) {
            loginSent = true;
            backend.executeRaw("LOGIN '" + escape(userName) + "' PASSWORD '" + escape(password) + "'");
        }
        boolean txnStmt = isTransactionStatement(t);
        if (!autoCommit && !inTx && !txnStmt) {
            backend.executeRaw("BEGIN");
            inTx = true;
        }
        JdbcResult r = backend.executeRaw(sql);
        if (txnStmt) {
            String up = t.toUpperCase(Locale.ROOT);
            if (up.startsWith("BEGIN") || up.startsWith("START")) {
                inTx = true; // START TRANSACTION 也开启事务，commit/rollback 才生效
            } else if (up.startsWith("COMMIT") || up.startsWith("ROLLBACK")) {
                inTx = false;
            }
        }
        return r;
    }

    /**
     * 元数据调用执行（#52）：与 {@link #execute} 的区别是不触发 autoCommit=false 的惰性 BEGIN——
     * 元数据查询（information_schema 等）非事务性，不应隐式开启用户事务；已存在事务中照常执行。
     * 认证（LOGIN）仍按需先行（远程连接元数据首调需先登录）。
     */
    JdbcResult executeMeta(String sql) throws SQLException {
        checkOpen();
        String t = sql.trim();
        if (!loginSent && needsLogin(t)) {
            loginSent = true;
            backend.executeRaw("LOGIN '" + escape(userName) + "' PASSWORD '" + escape(password) + "'");
        }
        return backend.executeRaw(sql);
    }

    /** 表清单（元数据用）。 */
    JdbcResult listTables() throws SQLException {
        checkOpen();
        return backend.listTables();
    }

    /** 后端列元数据（getColumns 用）。 */
    java.util.List<Object[]> tableColumns(String table) throws SQLException {
        checkOpen();
        return backend.tableColumns(table);
    }

    /** 后端访问（元数据用）。 */
    Backend backend() {
        return backend;
    }

    /** 连接 URL（元数据 getURL 用）。 */
    String url() {
        return url;
    }

    /** 认证用户名（元数据 getUserName 用）；未配置返回空串。 */
    String userName() {
        return userName == null ? "" : userName;
    }

    void register(DiatomStatement stmt) {
        openStatements.add(stmt);
    }

    void unregister(DiatomStatement stmt) {
        openStatements.remove(stmt);
    }

    private static boolean isTransactionStatement(String t) {
        if (t.isEmpty()) {
            return false;
        }
        String up = t.toUpperCase(Locale.ROOT);
        return up.startsWith("BEGIN") || up.startsWith("COMMIT")
                || up.startsWith("ROLLBACK") || up.startsWith("START");
    }

    /** P13 需惰性 LOGIN：配置了凭据，且首条语句不是认证语句本身。 */
    private boolean needsLogin(String t) {
        if (userName == null || userName.isEmpty()) {
            return false;
        }
        if (t.isEmpty()) {
            return true;
        }
        String up = t.toUpperCase(Locale.ROOT);
        return !up.startsWith("LOGIN") && !up.startsWith("LOGOUT");
    }

    /** SQL 字符串字面量转义：单引号翻倍。 */
    private static String escape(String s) {
        return s == null ? "" : s.replace("'", "''");
    }

    private void checkOpen() throws SQLException {
        if (closed) {
            throw new SQLException("connection is closed");
        }
    }

    // ==================== 语句创建 ====================

    @Override
    public Statement createStatement() throws SQLException {
        checkOpen();
        return new DiatomStatement(this);
    }

    @Override
    public Statement createStatement(int resultSetType, int resultSetConcurrency) throws SQLException {
        checkResultSetMode(resultSetType, resultSetConcurrency);
        return createStatement();
    }

    @Override
    public Statement createStatement(int resultSetType, int resultSetConcurrency, int resultSetHoldability)
            throws SQLException {
        checkResultSetMode(resultSetType, resultSetConcurrency);
        if (resultSetHoldability != ResultSet.HOLD_CURSORS_OVER_COMMIT
                && resultSetHoldability != ResultSet.CLOSE_CURSORS_AT_COMMIT) {
            throw new SQLException("invalid holdability: " + resultSetHoldability);
        }
        return createStatement();
    }

    @Override
    public PreparedStatement prepareStatement(String sql) throws SQLException {
        checkOpen();
        if (sql == null) {
            throw new SQLException("sql must be non-null");
        }
        return new DiatomPreparedStatement(this, sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency)
            throws SQLException {
        checkResultSetMode(resultSetType, resultSetConcurrency);
        return prepareStatement(sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency,
                                              int resultSetHoldability) throws SQLException {
        checkResultSetMode(resultSetType, resultSetConcurrency);
        return prepareStatement(sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int autoGeneratedKeys) throws SQLException {
        // 不支持 generated keys，忽略标志位
        return prepareStatement(sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int[] columnIndexes) throws SQLException {
        return prepareStatement(sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, String[] columnNames) throws SQLException {
        return prepareStatement(sql);
    }

    @Override
    public CallableStatement prepareCall(String sql) throws SQLException {
        throw new SQLFeatureNotSupportedException("stored procedures are not supported");
    }

    @Override
    public CallableStatement prepareCall(String sql, int resultSetType, int resultSetConcurrency)
            throws SQLException {
        throw new SQLFeatureNotSupportedException("stored procedures are not supported");
    }

    @Override
    public CallableStatement prepareCall(String sql, int resultSetType, int resultSetConcurrency,
                                         int resultSetHoldability) throws SQLException {
        throw new SQLFeatureNotSupportedException("stored procedures are not supported");
    }

    private static void checkResultSetMode(int resultSetType, int resultSetConcurrency) throws SQLException {
        if (resultSetType != ResultSet.TYPE_FORWARD_ONLY
                && resultSetType != ResultSet.TYPE_SCROLL_INSENSITIVE) {
            throw new SQLFeatureNotSupportedException("unsupported result set type: " + resultSetType);
        }
        if (resultSetConcurrency != ResultSet.CONCUR_READ_ONLY) {
            throw new SQLFeatureNotSupportedException("only read-only result sets are supported");
        }
    }

    @Override
    public String nativeSQL(String sql) {
        return sql; // 不支持 JDBC 转义语法，原样返回
    }

    // ==================== 事务 ====================

    @Override
    public boolean getAutoCommit() {
        return autoCommit;
    }

    @Override
    public void setAutoCommit(boolean autoCommit) throws SQLException {
        checkOpen();
        if (this.autoCommit == autoCommit) {
            return;
        }
        if (autoCommit) {
            // 关闭自动提交时的未决事务先提交（JDBC 规范）
            if (inTx) {
                try {
                    backend.executeRaw("COMMIT");
                } catch (SQLException e) {
                    if (!isNoActiveTransaction(e)) {
                        throw e;
                    }
                    // 服务端事务已结束（如 DDL 隐式提交）→ 视为已提交
                }
                inTx = false;
            }
        }
        this.autoCommit = autoCommit;
    }

    @Override
    public void commit() throws SQLException {
        checkOpen();
        if (autoCommit) {
            return; // 规范：自动提交模式下 commit 为 no-op
        }
        if (inTx) {
            try {
                backend.executeRaw("COMMIT");
            } catch (SQLException e) {
                if (!isNoActiveTransaction(e)) {
                    throw e;
                }
                // 服务端事务已结束（如 DDL 隐式提交，MySQL 语义）→ 视为正常提交
            }
            inTx = false;
        }
    }

    @Override
    public void rollback() throws SQLException {
        checkOpen();
        if (autoCommit) {
            return;
        }
        if (inTx) {
            try {
                backend.executeRaw("ROLLBACK");
            } catch (SQLException e) {
                if (!isNoActiveTransaction(e)) {
                    throw e;
                }
                // 服务端事务已结束 → 回滚无可回滚，视为成功（对齐 MySQL/PostgreSQL 语义）
            }
            inTx = false;
        }
    }

    /** 服务端事务已因 DDL 隐式提交等结束而连接层仍认为在事务中：JDBC 级 commit/rollback 应为 no-op。 */
    private static boolean isNoActiveTransaction(SQLException e) {
        String m = e.getMessage();
        return m != null && m.contains("no active transaction");
    }

    @Override
    public void rollback(Savepoint savepoint) throws SQLException {
        throw new SQLFeatureNotSupportedException("savepoints are not supported");
    }

    @Override
    public int getTransactionIsolation() throws SQLException {
        checkOpen();
        return isolation;
    }

    @Override
    public void setTransactionIsolation(int level) throws SQLException {
        checkOpen();
        if (inTx) {
            throw new SQLFeatureNotSupportedException(
                    "cannot change isolation level inside an active transaction");
        }
        backend.setTransactionIsolation(level);
        this.isolation = level;
    }

    // ==================== 元数据 ====================

    @Override
    public DatabaseMetaData getMetaData() throws SQLException {
        checkOpen();
        return new DiatomDatabaseMetaData(this);
    }

    // ==================== 状态 ====================

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public void close() throws SQLException {
        if (closed) {
            return;
        }
        SQLException first = null;
        for (DiatomStatement s : openStatements) {
            try {
                s.closeInternal();
            } catch (SQLException e) {
                if (first == null) {
                    first = e;
                }
            }
        }
        openStatements.clear();
        try {
            backend.close();
        } catch (SQLException e) {
            if (first == null) {
                first = e;
            }
        } finally {
            closed = true;
        }
        if (first != null) {
            throw first;
        }
    }

    @Override
    public boolean isValid(int timeout) throws SQLException {
        if (timeout < 0) {
            throw new SQLException("timeout must be >= 0");
        }
        if (closed) {
            return false;
        }
        try {
            // B13：超时 >0 时临时把网络超时设为 timeout*1000（秒→毫秒），校验后恢复；
            // 嵌入式无网络通道（不支持设超时）→ 直接校验（超时自然满足）
            if (timeout > 0) {
                int old = backend.getNetworkTimeout();
                boolean applied = false;
                try {
                    backend.setNetworkTimeout(timeout * 1000);
                    applied = true;
                    return backend.isValid();
                } catch (SQLFeatureNotSupportedException e) {
                    return backend.isValid();
                } finally {
                    if (applied) {
                        backend.setNetworkTimeout(old);
                    }
                }
            }
            return backend.isValid();
        } catch (SQLException e) {
            return false;
        }
    }

    @Override
    public SQLWarning getWarnings() {
        return warnings;
    }

    @Override
    public void clearWarnings() {
        warnings = null;
    }

    void setWarnings(SQLWarning w) {
        warnings = w;
    }

    // ==================== 只读 / catalog / holdability ====================

    @Override
    public void setReadOnly(boolean readOnly) {
        this.readOnly = readOnly;
    }

    @Override
    public boolean isReadOnly() {
        return readOnly;
    }

    @Override
    public void setCatalog(String catalog) {
        this.catalog = catalog;
    }

    @Override
    public String getCatalog() {
        return catalog;
    }

    @Override
    public void setHoldability(int holdability) throws SQLException {
        if (holdability != ResultSet.HOLD_CURSORS_OVER_COMMIT
                && holdability != ResultSet.CLOSE_CURSORS_AT_COMMIT) {
            throw new SQLException("invalid holdability: " + holdability);
        }
        this.holdability = holdability;
    }

    @Override
    public int getHoldability() {
        return holdability;
    }

    // ==================== Savepoint / type map ====================

    @Override
    public Savepoint setSavepoint() throws SQLException {
        throw new SQLFeatureNotSupportedException("savepoints are not supported");
    }

    @Override
    public Savepoint setSavepoint(String name) throws SQLException {
        throw new SQLFeatureNotSupportedException("savepoints are not supported");
    }

    @Override
    public void releaseSavepoint(Savepoint savepoint) throws SQLException {
        throw new SQLFeatureNotSupportedException("savepoints are not supported");
    }

    @Override
    public void setTypeMap(Map<String, Class<?>> map) throws SQLException {
        throw new SQLFeatureNotSupportedException("type maps are not supported");
    }

    @Override
    public Map<String, Class<?>> getTypeMap() {
        return Collections.emptyMap();
    }

    // ==================== client info ====================

    @Override
    public void setClientInfo(String name, String value) {
        // 忽略（无 client info 支持）
    }

    @Override
    public void setClientInfo(Properties properties) {
        // 忽略
    }

    @Override
    public String getClientInfo(String name) {
        return null;
    }

    @Override
    public Properties getClientInfo() {
        return new Properties();
    }

    // ==================== 网络 / schema ====================

    @Override
    public void setNetworkTimeout(Executor executor, int milliseconds) throws SQLException {
        if (milliseconds < 0) {
            throw new SQLException("network timeout must be >= 0");
        }
        checkOpen();
        // B13：远程映射到 NetClient SO_TIMEOUT；嵌入式抛 SQLFeatureNotSupportedException
        backend.setNetworkTimeout(milliseconds);
    }

    @Override
    public int getNetworkTimeout() throws SQLException {
        checkOpen();
        return backend.getNetworkTimeout();
    }

    @Override
    public void abort(Executor executor) throws SQLException {
        if (closed) {
            return;
        }
        try {
            backend.close();
        } finally {
            closed = true;
        }
    }

    @Override
    public void setSchema(String schema) {
        // 忽略（无 schema 概念）
    }

    @Override
    public String getSchema() {
        return null;
    }

    // ==================== 不支持的类型工厂 ====================

    @Override
    public Blob createBlob() throws SQLException {
        throw new SQLFeatureNotSupportedException("Blob is not supported");
    }

    @Override
    public Clob createClob() throws SQLException {
        throw new SQLFeatureNotSupportedException("Clob is not supported");
    }

    @Override
    public NClob createNClob() throws SQLException {
        throw new SQLFeatureNotSupportedException("NClob is not supported");
    }

    @Override
    public SQLXML createSQLXML() throws SQLException {
        throw new SQLFeatureNotSupportedException("SQLXML is not supported");
    }

    @Override
    public Array createArrayOf(String typeName, Object[] elements) throws SQLException {
        throw new SQLFeatureNotSupportedException("arrays are not supported");
    }

    @Override
    public Struct createStruct(String typeName, Object[] attributes) throws SQLException {
        throw new SQLFeatureNotSupportedException("structs are not supported");
    }

    // ==================== wrapper ====================

    @Override
    @SuppressWarnings("unchecked")
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return (T) this;
        }
        throw new SQLException("not a wrapper for " + iface.getName());
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return iface.isInstance(this);
    }
}
