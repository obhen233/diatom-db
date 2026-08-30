package com.github.obhen233.jdbc;

import com.github.obhen233.net.client.NetClient;
import com.github.obhen233.net.protocol.ResultPacket;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Collections;
import java.util.List;

/**
 * 远程后端（P11）：复用 diatom-protocol 的阻塞 Socket 客户端连接 {@code DatabaseServer}。
 * <p>
 * 全部能力经线协议（{@code NetClient.execute/listTables}）获得；事务（BEGIN/COMMIT/ROLLBACK）
 * 作为普通 SQL 发给服务端，由服务端 {@code Session} 按连接隔离。隔离级别是服务端配置，
 * 远程连接不支持修改。
 * <p>
 * 仅依赖 protocol 模块 + JDK，可被 thin 远程驱动 jar 独立加载。
 */
final class RemoteBackend implements Backend {

    private final NetClient client;
    private boolean closed;

    /** 默认 UTF-8（不发握手，P10 兼容）。 */
    RemoteBackend(String host, int port) throws SQLException {
        this(host, port, StandardCharsets.UTF_8, 0);
    }

    /** 指定连接字符集（P14）：非 UTF-8 时 NetClient 发握手，服务端按该字符集编解码。 */
    RemoteBackend(String host, int port, Charset charset) throws SQLException {
        this(host, port, charset, 0);
    }

    /** 指定连接字符集 + 读超时（#20）：超时毫秒传给 NetClient 的 SO_TIMEOUT（0 = 无限）。 */
    RemoteBackend(String host, int port, Charset charset, int readTimeoutMillis) throws SQLException {
        try {
            this.client = new NetClient(host, port, charset, readTimeoutMillis);
        } catch (IOException e) {
            throw new SQLException("cannot connect to diatom server at " + host + ":" + port
                    + ": " + e.getMessage(), "08001", e);
        }
    }

    @Override
    public JdbcResult executeRaw(String sql) throws SQLException {
        checkOpen();
        try {
            return toResult(client.execute(sql));
        } catch (IOException e) {
            throw new SQLException("communication error: " + e.getMessage(), "08S01", e);
        }
    }

    @Override
    public JdbcResult listTables() throws SQLException {
        checkOpen();
        try {
            return toResult(client.listTables());
        } catch (IOException e) {
            throw new SQLException("communication error: " + e.getMessage(), "08S01", e);
        }
    }

    @Override
    public List<Object[]> tableColumns(String table) throws SQLException {
        checkOpen();
        return Collections.emptyList(); // 远程协议未含列元数据，不支持
    }

    @Override
    public boolean supportsAlterTable() {
        // 远程协议无引擎自省；服务端默认 row_mvcc 不支持 ALTER，保守报告 false
        return false;
    }

    @Override
    public int transactionIsolation() {
        return Connection.TRANSACTION_REPEATABLE_READ; // 服务端默认 row_mvcc 快照隔离
    }

    @Override
    public void setTransactionIsolation(int level) throws SQLException {
        // B14：服务端固定 RR（快照隔离），显式设 RR 视为成功 no-op；其它级别拒绝
        if (level == Connection.TRANSACTION_REPEATABLE_READ) {
            return;
        }
        throw new SQLFeatureNotSupportedException(
                "isolation level is configured on the server for remote connections");
    }

    @Override
    public boolean isValid() throws SQLException {
        if (closed) {
            return false;
        }
        try {
            ResultPacket r = client.listTables();
            return r.kind() != ResultPacket.Kind.ERROR;
        } catch (IOException e) {
            return false;
        }
    }

    @Override
    public void setNetworkTimeout(int milliseconds) throws SQLException {
        checkOpen();
        try {
            client.setSoTimeout(milliseconds);
        } catch (IOException e) {
            throw new SQLException("failed to set network timeout: " + e.getMessage(), e);
        }
    }

    @Override
    public int getNetworkTimeout() throws SQLException {
        checkOpen();
        try {
            return client.getSoTimeout();
        } catch (IOException e) {
            throw new SQLException("failed to get network timeout: " + e.getMessage(), e);
        }
    }

    @Override
    public void close() throws SQLException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            client.close();
        } catch (IOException e) {
            throw new SQLException("failed to close remote connection: " + e.getMessage(), e);
        }
    }

    private void checkOpen() throws SQLException {
        if (closed) {
            throw new SQLException("connection is closed");
        }
    }

    /** P29：数值错误码 → SQLSTATE（thin 薄 jar 不依赖 core 的 ErrorCode 枚举，本地映射兜底 HY000）。 */
    private static String sqlStateOf(int code) {
        switch (code / 1000) {
            case 1:
                return "42000"; // 解析类
            case 3:
                return code == 3001 ? "42000" : "28000"; // 权限 / 认证
            case 4:
                return "40001"; // 事务/锁
            case 6:
                return "08S01"; // 协议/通信
            default:
                break;
        }
        switch (code) {
            case 2002:
                return "42S02"; // table not found
            case 2003:
                return "42S22"; // column not found
            case 2005:
                return "23000"; // duplicate key
            default:
                return "HY000"; // 通用执行/存储/内部
        }
    }

    private static JdbcResult toResult(ResultPacket r) throws SQLException {
        switch (r.kind()) {
            case OK:
                return JdbcResult.ok(r.affectedRows(), r.message() == null ? "" : r.message());
            case QUERY:
                return JdbcResult.query(r.columns(), r.types(), r.rows());
            case ERROR:
                String msg = r.errorMessage();
                if (r.errorLine() > 0 || r.errorCol() > 0) {
                    msg = msg + " (line " + r.errorLine() + ", col " + r.errorCol() + ")";
                }
                int code = r.errorCode();
                throw new SQLException(msg, sqlStateOf(code), code);
            default:
                throw new SQLException("unknown result kind: " + r.kind());
        }
    }
}
