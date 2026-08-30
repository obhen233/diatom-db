package com.github.obhen233.jdbc;

import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * DiatomDB JDBC 语句（P11）：普通 Statement。executeQuery/executeUpdate/execute 经
 * {@link DiatomConnection#execute} 派发到后端。同语句同时只保留一个打开的 ResultSet
 * （打开新结果时自动关闭旧结果，符合 JDBC 约定）。
 */
public class DiatomStatement implements Statement {

    protected final DiatomConnection connection;
    private final List<DiatomResultSet> openResults = new ArrayList<>();
    private DiatomResultSet currentResult;
    private long currentUpdateCount = -1;
    private boolean closed;
    private boolean closeOnCompletion;
    private int queryTimeout;
    private int fetchSize;
    private int maxRows;
    private final List<String> batch = new ArrayList<>();

    DiatomStatement(DiatomConnection connection) {
        this.connection = connection;
        connection.register(this);
    }

    @Override
    public ResultSet executeQuery(String sql) throws SQLException {
        checkOpen();
        JdbcResult r = connection.execute(sql);
        if (!r.isQuery) {
            throw new SQLException("executeQuery() cannot execute a statement that returns no result set");
        }
        return setResult(r);
    }

    @Override
    public int executeUpdate(String sql) throws SQLException {
        checkOpen();
        JdbcResult r = connection.execute(sql);
        if (r.isQuery) {
            throw new SQLException("executeUpdate() cannot execute a query that returns rows");
        }
        currentResult = null;
        currentUpdateCount = r.affectedRows;
        return (int) Math.min(r.affectedRows, Integer.MAX_VALUE);
    }

    @Override
    public boolean execute(String sql) throws SQLException {
        checkOpen();
        JdbcResult r = connection.execute(sql);
        if (r.isQuery) {
            setResult(r);
            return true;
        }
        currentResult = null;
        currentUpdateCount = r.affectedRows;
        return false;
    }

    private ResultSet setResult(JdbcResult r) throws SQLException {
        DiatomResultSet rs = new DiatomResultSet(this, r);
        openResults.add(rs); // 先登记新结果，再关旧结果，避免 closeOnCompletion 误关语句
        if (currentResult != null) {
            currentResult.close();
        }
        currentResult = rs;
        return rs;
    }

    /** DiatomResultSet.close() 回调：移除开放结果；当前结果关闭后更新计数复位（-1）；closeOnCompletion 时关语句。 */
    void resultSetClosed(DiatomResultSet rs) {
        openResults.remove(rs);
        if (rs == currentResult) {
            currentResult = null;
            currentUpdateCount = -1; // 对齐 MySQL：当前 ResultSet 关闭后 getUpdateCount 返回 -1
        }
        if (closeOnCompletion && openResults.isEmpty()) {
            try {
                close();
            } catch (SQLException ignore) {
                // best-effort
            }
        }
    }

    @Override
    public void close() throws SQLException {
        closeInternal();
    }

    /** 关闭（不校验连接状态，供连接关闭时批量调用）。 */
    void closeInternal() throws SQLException {
        if (closed) {
            return;
        }
        closed = true;
        for (DiatomResultSet rs : new ArrayList<DiatomResultSet>(openResults)) {
            rs.closeInternal();
        }
        openResults.clear();
        currentResult = null;
        connection.unregister(this);
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public Connection getConnection() {
        return connection;
    }

    // ==================== 结果访问 ====================

    @Override
    public ResultSet getResultSet() {
        return currentResult;
    }

    @Override
    public int getUpdateCount() {
        if (currentResult != null) {
            return -1; // 当前结果是 ResultSet
        }
        return (int) Math.min(currentUpdateCount, Integer.MAX_VALUE);
    }

    @Override
    public boolean getMoreResults() throws SQLException {
        if (currentResult != null) {
            currentResult.close();
            currentResult = null;
        }
        currentUpdateCount = -1;
        return false;
    }

    @Override
    public boolean getMoreResults(int current) throws SQLException {
        return getMoreResults();
    }

    @Override
    public ResultSet getGeneratedKeys() throws SQLException {
        // 不支持 generated keys → 空结果集
        return DiatomResultSet.of(
                new String[]{"GENERATED_KEY"},
                new String[]{"BIGINT"},
                new ArrayList<Object[]>());
    }

    // ==================== 批量 ====================

    @Override
    public void addBatch(String sql) throws SQLException {
        checkOpen();
        batch.add(sql);
    }

    @Override
    public void clearBatch() throws SQLException {
        checkOpen();
        batch.clear();
    }

    @Override
    public int[] executeBatch() throws SQLException {
        checkOpen();
        int n = batch.size();
        int[] out = new int[n];
        int processed = 0;
        try {
            for (int i = 0; i < n; i++) {
                out[i] = executeUpdate(batch.get(i));
                processed = i + 1;
            }
        } catch (SQLException e) {
            // B12：失败抛 BatchUpdateException，updateCounts 含成功项计数 + 失败项 EXECUTE_FAILED + 未执行项 0
            int[] partial = new int[n];
            for (int i = 0; i < n; i++) {
                partial[i] = i < processed ? out[i]
                        : (i == processed ? Statement.EXECUTE_FAILED : 0);
            }
            batch.clear();
            throw new BatchUpdateException(e.getMessage(), e.getSQLState(), partial, e);
        }
        batch.clear();
        return out;
    }

    // ==================== execute 变体（忽略 generated keys 标志） ====================

    @Override
    public boolean execute(String sql, int autoGeneratedKeys) throws SQLException {
        return execute(sql);
    }

    @Override
    public boolean execute(String sql, int[] columnIndexes) throws SQLException {
        return execute(sql);
    }

    @Override
    public boolean execute(String sql, String[] columnNames) throws SQLException {
        return execute(sql);
    }

    @Override
    public int executeUpdate(String sql, int autoGeneratedKeys) throws SQLException {
        return executeUpdate(sql);
    }

    @Override
    public int executeUpdate(String sql, int[] columnIndexes) throws SQLException {
        return executeUpdate(sql);
    }

    @Override
    public int executeUpdate(String sql, String[] columnNames) throws SQLException {
        return executeUpdate(sql);
    }

    // ==================== 提示/参数（接受但大多忽略） ====================

    @Override
    public void setQueryTimeout(int seconds) {
        this.queryTimeout = seconds;
    }

    @Override
    public int getQueryTimeout() {
        return queryTimeout;
    }

    @Override
    public void setFetchSize(int rows) {
        this.fetchSize = rows;
    }

    @Override
    public int getFetchSize() {
        return fetchSize;
    }

    @Override
    public void setMaxRows(int max) {
        this.maxRows = max;
    }

    @Override
    public int getMaxRows() {
        return maxRows;
    }

    @Override
    public void setEscapeProcessing(boolean enable) {
        // 忽略（不支持转义语法）
    }

    @Override
    public void setFetchDirection(int direction) throws SQLException {
        if (direction != ResultSet.FETCH_FORWARD) {
            throw new SQLException("unsupported fetch direction: " + direction);
        }
    }

    @Override
    public int getFetchDirection() {
        return ResultSet.FETCH_FORWARD;
    }

    @Override
    public void setMaxFieldSize(int max) {
        // 忽略
    }

    @Override
    public int getMaxFieldSize() {
        return 0;
    }

    @Override
    public void setCursorName(String name) throws SQLException {
        throw new SQLFeatureNotSupportedException("cursor names are not supported");
    }

    @Override
    public void setPoolable(boolean poolable) {
        // 忽略（无连接池语义）
    }

    @Override
    public boolean isPoolable() {
        return false;
    }

    @Override
    public void closeOnCompletion() {
        closeOnCompletion = true;
    }

    @Override
    public boolean isCloseOnCompletion() {
        return closeOnCompletion;
    }

    @Override
    public SQLWarning getWarnings() {
        return null;
    }

    @Override
    public void clearWarnings() {
        // 无警告
    }

    @Override
    public void cancel() throws SQLException {
        throw new SQLFeatureNotSupportedException("query cancellation is not supported");
    }

    @Override
    public int getResultSetHoldability() {
        return connection.getHoldability();
    }

    @Override
    public int getResultSetType() {
        return ResultSet.TYPE_SCROLL_INSENSITIVE;
    }

    @Override
    public int getResultSetConcurrency() {
        return ResultSet.CONCUR_READ_ONLY;
    }

    private void checkOpen() throws SQLException {
        if (closed) {
            throw new SQLException("statement is closed");
        }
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
