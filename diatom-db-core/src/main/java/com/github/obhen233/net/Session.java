package com.github.obhen233.net;

import com.github.obhen233.engine.SessionScopedEngine;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.exec.Executor;
import com.github.obhen233.exec.QueryResult;
import com.github.obhen233.exec.SessionState;
import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.net.protocol.ResultPacket;
import com.github.obhen233.sql.SqlParseException;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 连接级会话（P10 网络层）：每个连接一个实例，持有独立的会话事务状态
 * （{@link SessionScopedEngine#newTransactionContext()}），使同一连接内
 * BEGIN/COMMIT/ROLLBACK 构成的事务在其生命周期内始终绑定到本连接，与其它连接
 * （即使共享 Netty EventLoop 线程）互不干扰。
 * <p>
 * {@link #execute(String)} 经 {@link SessionScopedEngine#runInSession} 把引擎当前线程的
 * 事务槽临时切换到本会话的上下文执行 SQL；连接断开时 {@link #close()} 回滚未提交事务
 * （best-effort，忽略回滚异常）。支持会话级事务隔离的引擎：row_mvcc（P10）、
 * row_disk（B7 扩展）。
 * <p>
 * 对不支持会话隔离的引擎（row_mem/col_mem/col_disk），退化为共享引擎默认上下文：
 * 事务不按连接隔离（文档约定仅上述两个引擎为多连接事务安全引擎）。
 * <p>
 * P14 连接级字符集：默认 UTF-8，握手后经 {@link #setCharset} 切换；SQL 解码与结果编码
 * 由 {@link SqlHandler} 按 {@link #charset()} 走 {@code WireCodec} 的字符集重载。
 */
public final class Session implements AutoCloseable {

    /** 会话工厂：DatabaseServer 每来一条新连接调用一次创建。 */
    public interface Factory {
        Session create();
    }

    @SuppressWarnings("unchecked")
    private static SessionScopedEngine<Object> scopedOf(StorageEngine engine) {
        return engine instanceof SessionScopedEngine
                ? (SessionScopedEngine<Object>) engine : null;
    }

    private final StorageEngine engine;
    private final Executor executor;
    private final SessionScopedEngine<Object> scoped; // null = 非会话隔离引擎
    private final Object sctx;                         // null = 非会话隔离引擎
    private final SessionState sessionState = new SessionState(); // P23 连接级会话状态
    private Charset charset = StandardCharsets.UTF_8;

    public Session(StorageEngine engine, Executor executor) {
        this.engine = engine;
        this.executor = executor;
        this.scoped = scopedOf(engine);
        this.sctx = scoped == null ? null : scoped.newTransactionContext();
    }

    /** 设置连接字符集（P14 握手后调用）。 */
    public void setCharset(Charset charset) {
        this.charset = charset != null ? charset : StandardCharsets.UTF_8;
    }

    /** P28 设置对端连接主机（channelActive 时绑定，供 'user'@'host' 认证匹配）。 */
    public void setHost(String host) {
        sessionState.setHost(host);
    }

    /** 连接字符集（P14；默认 UTF-8）。 */
    public Charset charset() {
        return charset;
    }

    /** 执行一条 SQL，返回结果包；任何异常都收敛为 ERROR 包（不向连接抛）。 */
    public ResultPacket execute(String sql) {
        try {
            QueryResult r;
            if (scoped != null) {
                r = scoped.runInSession(sctx, () -> executor.runInSession(sessionState, () -> executor.execute(sql)));
            } else {
                r = executor.runInSession(sessionState, () -> executor.execute(sql));
            }
            return toPacket(r);
        } catch (SqlParseException e) {
            return ResultPacket.error(e.line(), e.col(), e.getMessage(), e.getErrorCode());
        } catch (SqlExecException e) {
            return ResultPacket.error(0, 0, e.getMessage(), e.getErrorCode());
        } catch (RuntimeException e) {
            return ResultPacket.error(0, 0,
                    e.getMessage() == null ? e.toString() : e.getMessage(),
                    com.github.obhen233.type.errorcode.ErrorCodes.resolve(e));
        }
    }

    /** 枚举全部表名（P11 JDBC 元数据）：返回单列 QUERY 包 {@code [TABLE_NAME] VARCHAR}。 */
    public ResultPacket listTables() {
        try {
            List<String> names = new ArrayList<>(engine.tableNames());
            java.util.Collections.sort(names);
            List<Object[]> rows = new ArrayList<>(names.size());
            for (String n : names) {
                rows.add(new Object[]{n});
            }
            return ResultPacket.query(java.util.Collections.singletonList("TABLE_NAME"),
                    java.util.Collections.singletonList("VARCHAR"), rows);
        } catch (RuntimeException e) {
            return ResultPacket.error(0, 0, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** 连接断开：回滚本会话未提交事务（事务内的行锁同时被释放）。 */
    @Override
    public void close() {
        if (scoped != null) {
            scoped.rollbackSession(sctx);
        }
    }

    private static ResultPacket toPacket(QueryResult r) {
        if (r.columns().isEmpty()) {
            return ResultPacket.ok(r.affectedRows(), r.message() == null ? "" : r.message());
        }
        List<Object[]> rows = new ArrayList<>(r.rows().size());
        for (Object[] row : r.rows()) {
            rows.add(row.clone());
        }
        return ResultPacket.query(r.columns(), r.types(), rows);
    }
}
