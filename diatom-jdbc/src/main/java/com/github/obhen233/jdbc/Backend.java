package com.github.obhen233.jdbc;

import java.sql.SQLException;
import java.util.List;

/**
 * JDBC 双后端抽象（P11）：嵌入式（进程内引擎 + Executor）与远程（复用 diatom-protocol
 * 的 NetClient）实现同一接口，{@link DiatomConnection} 据此统一驱动两层语义。
 * <p>
 * 本接口只声明"原语"操作：SQL 执行、表清单、列元数据、隔离级别、有效性。事务编排
 * （autoCommit=false 时的惰性 BEGIN、commit/rollback）在 {@link DiatomConnection} 层完成，
 * 与后端无关，避免两处重复。
 * <p>
 * 类加载约束（thin jar）：本接口与 {@link JdbcResult} 只依赖 JDK + diatom-protocol
 * （{@code NetClient/ResultPacket} 在 protocol 模块）。任何引用 core 的类型只能出现在
 * {@link EmbeddedBackend}（嵌入式路径才会加载），确保薄远程驱动不含引擎也能运行。
 */
interface Backend extends AutoCloseable {

    /** 原语：执行一条 SQL 并返回结果（不做事务编排；语句原样发给引擎/服务端）。 */
    JdbcResult executeRaw(String sql) throws SQLException;

    /** 原语：请求表清单（QUERY 结果 {@code [TABLE_NAME] VARCHAR}）。 */
    JdbcResult listTables() throws SQLException;

    /**
     * 表的列元数据（JDBC getColumns 用）：每行 {@code Object[]{name, typeName, nullable, primaryKey}}。
     * 远程协议未含列元数据时返回空列表。
     */
    List<Object[]> tableColumns(String table) throws SQLException;

    /**
     * 是否支持 ALTER TABLE（元数据诚实化 #18）：嵌入式按实际引擎能力（row_mem/row_disk 等为
     * true，row_mvcc 与列存引擎（col_mem/col_disk）及 tsdb 为 false）；远程无引擎自省，
     * 保守返回 false（服务端默认 row_mvcc）。
     */
    boolean supportsAlterTable();

    /** 当前默认事务隔离级别（{@link java.sql.Connection#TRANSACTION_*}）。 */
    int transactionIsolation() throws SQLException;

    /** 设置隔离级别；不支持时抛 {@link java.sql.SQLFeatureNotSupportedException}。 */
    void setTransactionIsolation(int level) throws SQLException;

    /** 连接是否有效（未关闭且可执行）。 */
    boolean isValid() throws SQLException;

    /** 设置网络超时（毫秒）；无网络通道（嵌入式）抛 {@link java.sql.SQLFeatureNotSupportedException}。 */
    void setNetworkTimeout(int milliseconds) throws SQLException;

    /** 当前网络超时（毫秒）；嵌入式返回 0（无网络通道）。 */
    int getNetworkTimeout() throws SQLException;

    @Override
    void close() throws SQLException;
}
