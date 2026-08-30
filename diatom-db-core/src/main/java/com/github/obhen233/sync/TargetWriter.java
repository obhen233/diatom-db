package com.github.obhen233.sync;

import com.github.obhen233.engine.Row;
import com.github.obhen233.exec.Values;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 目标库写入器（P30 慢吐）：持 {@link java.sql.Connection}，按表缓存 PreparedStatement，
 * 批量提交到目标库。
 * <ul>
 *   <li>OLTP：{@code INSERT..ON DUPLICATE KEY UPDATE}（PG：{@code ON CONFLICT ... DO UPDATE}）
 *       按主键去重 —— 重复推送收敛，at-least-once 不脏；</li>
 *   <li>BI：{@code INSERT IGNORE}（PG：{@code ON CONFLICT DO NOTHING}）幂等追加；</li>
 *   <li>DELETE 仅 OLTP 支持（BI append-only 由 SyncEngine 跳过）；</li>
 *   <li>值经 {@link Values#decode} 规范化后 {@code setObject}（VARBINARY 走 {@code setBytes}，
 *       null 走 {@code setObject(idx, null)}）。</li>
 * </ul>
 * 批语义：{@code addBatch} 积累，达 {@code batchSize/maxBatchBytes} 阈值或显式 {@link #flush()}
 * 时 {@code executeBatch + commit}；失败即回滚并清空脏批，调用方（SyncEngine）重试。
 * fan-in：{@code sourceId} 非 null 时每行写入 {@code target.targetId()} 作为 source_id。
 */
public final class TargetWriter implements AutoCloseable {

    private final SyncTarget target;
    private final Connection conn;
    private final Charset charset = StandardCharsets.UTF_8;
    private final Map<String, PreparedStatement> stmts = new HashMap<>();
    private final Set<PreparedStatement> dirty = new HashSet<>();
    private int pendingCount;
    private long pendingBytes;

    public TargetWriter(SyncTarget target) throws SQLException {
        this.target = target;
        this.conn = DriverManager.getConnection(target.targetUrl(), target.user(), target.password());
        this.conn.setAutoCommit(false);
    }

    private boolean pg() {
        return TypeMapper.isPostgres(target.dialect());
    }

    private String quote(String name) {
        return TypeMapper.quote(name, target.dialect());
    }

    // ==================== DDL ====================

    /** 建表（IF NOT EXISTS；目标表名 = schema 表名）。 */
    public void createTableIfAbsent(Schema schema) throws SQLException {
        createTableIfAbsent(schema, schema.tableName());
    }

    /** 建表（IF NOT EXISTS；指定目标表名）。 */
    public void createTableIfAbsent(Schema schema, String targetTable) throws SQLException {
        String ddl = TypeMapper.createTable(schema, target.dialect(), targetTable, target.sourceId());
        try (Statement st = conn.createStatement()) {
            st.execute(ddl);
        }
    }

    public void dropTable(String table) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + quote(table));
        }
    }

    public void truncate(String table) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("TRUNCATE TABLE " + quote(table));
        }
    }

    // ==================== DML ====================

    /** INSERT/UPDATE → OLTP upsert / BI append（主键去重幂等）。 */
    public void upsert(String table, Schema schema, Row row) throws SQLException {
        PreparedStatement ps = upsertStmt(table, schema);
        int idx = bindRow(ps, schema, row, 1, true);
        if (target.mode() == SyncTarget.Mode.OLTP) {
            bindRow(ps, schema, row, idx, false); // UPDATE 子句参数（仅非主键列）
        }
        ps.addBatch();
        dirty.add(ps);
        note(row);
        maybeAutoFlush();
    }

    /** DELETE（仅 OLTP 调用；BI 由 SyncEngine 跳过）。 */
    public void delete(String table, Schema schema, byte[] pkBytes) throws SQLException {
        PreparedStatement ps = deleteStmt(table, schema);
        int idx = 1;
        if (target.sourceId() != null) {
            ps.setString(idx++, target.targetId());
        }
        setValue(ps, idx, schema.column(schema.primaryKeyIndex()).type(), pkBytes);
        ps.addBatch();
        dirty.add(ps);
        pendingCount++;
        pendingBytes += pkBytes == null ? 0 : pkBytes.length;
        maybeAutoFlush();
    }

    /** 提交挂起批次（executeBatch + commit）；失败回滚并清空脏批。 */
    public void flush() throws SQLException {
        if (dirty.isEmpty()) {
            return;
        }
        try {
            for (PreparedStatement ps : dirty) {
                ps.executeBatch();
            }
            conn.commit();
        } catch (SQLException e) {
            for (PreparedStatement ps : dirty) {
                try {
                    ps.clearBatch();
                } catch (SQLException ignore) {
                    // 清理尽力而为
                }
            }
            try {
                conn.rollback();
            } catch (SQLException ignore) {
                // 连接已断时回滚失败可忽略
            }
            throw e;
        } finally {
            dirty.clear();
            pendingCount = 0;
            pendingBytes = 0;
        }
    }

    @Override
    public void close() throws SQLException {
        try {
            for (PreparedStatement ps : stmts.values()) {
                try {
                    ps.close();
                } catch (SQLException ignore) {
                    // 继续关闭其余语句
                }
            }
            stmts.clear();
            dirty.clear();
            conn.close();
        } finally {
            // 不在此提交：调用方决定提交点
        }
    }

    // ==================== 内部 ====================

    private void maybeAutoFlush() throws SQLException {
        if (pendingCount >= target.batchSize() || pendingBytes >= target.maxBatchBytes()) {
            flush();
        }
    }

    private void note(Row row) {
        pendingCount++;
        pendingBytes += 32L + 16L * row.size();
        for (int i = 0; i < row.size(); i++) {
            byte[] v = row.get(i);
            if (v != null) {
                pendingBytes += v.length;
            }
        }
    }

    /** 绑定整行（含可选 source_id）；返回下一参数位。 */
    private int bindRow(PreparedStatement ps, Schema schema, Row row, int start, boolean includeSourceId)
            throws SQLException {
        int idx = start;
        for (int i = 0; i < schema.columnCount(); i++) {
            if (!includeSourceId && i == schema.primaryKeyIndex()) {
                continue; // UPDATE 子句不绑定主键列
            }
            idx = setValue(ps, idx, schema.column(i).type(), row.get(i));
        }
        if (includeSourceId && target.sourceId() != null) {
            ps.setString(idx++, target.targetId());
        }
        return idx;
    }

    private int setValue(PreparedStatement ps, int idx, DataType type, byte[] data) throws SQLException {
        Object v = data == null ? null : Values.decode(type, data, charset);
        if (v instanceof byte[]) {
            ps.setBytes(idx, (byte[]) v);
        } else {
            ps.setObject(idx, v);
        }
        return idx + 1;
    }

    private PreparedStatement upsertStmt(String table, Schema schema) throws SQLException {
        String key = "up:" + table;
        PreparedStatement ps = stmts.get(key);
        if (ps != null) {
            return ps;
        }
        if (schema.primaryKeyIndex() < 0) {
            throw new IllegalArgumentException("target upsert requires a primary key on table " + table);
        }
        List<String> cols = new ArrayList<>();
        for (Schema.Column c : schema.columns()) {
            cols.add(quote(c.name()));
        }
        if (target.sourceId() != null) {
            cols.add(quote(target.sourceId()));
        }
        List<String> updateCols = new ArrayList<>();
        for (int i = 0; i < schema.columnCount(); i++) {
            if (i == schema.primaryKeyIndex()) {
                continue;
            }
            updateCols.add(quote(schema.column(i).name()) + "=?");
        }
        StringBuilder sql = new StringBuilder();
        if (target.mode() == SyncTarget.Mode.BI) {
            sql.append("INSERT ");
            if (!pg()) {
                sql.append("IGNORE ");
            }
            sql.append("INTO ").append(quote(table)).append(" (").append(String.join(", ", cols))
                    .append(") VALUES (").append(questionMarks(cols.size())).append(')');
            if (pg()) {
                sql.append(" ON CONFLICT DO NOTHING");
            }
        } else {
            sql.append("INSERT INTO ").append(quote(table)).append(" (").append(String.join(", ", cols))
                    .append(") VALUES (").append(questionMarks(cols.size())).append(')');
            if (pg()) {
                sql.append(" ON CONFLICT (").append(String.join(", ", conflictCols(schema)))
                        .append(") DO UPDATE SET ").append(String.join(", ", updateCols));
            } else {
                sql.append(" ON DUPLICATE KEY UPDATE ").append(String.join(", ", updateCols));
            }
        }
        ps = conn.prepareStatement(sql.toString());
        stmts.put(key, ps);
        return ps;
    }

    private List<String> conflictCols(Schema schema) {
        List<String> cols = new ArrayList<>();
        if (target.sourceId() != null) {
            cols.add(quote(target.sourceId()));
        }
        cols.add(quote(schema.column(schema.primaryKeyIndex()).name()));
        return cols;
    }

    private PreparedStatement deleteStmt(String table, Schema schema) throws SQLException {
        String key = "del:" + table;
        PreparedStatement ps = stmts.get(key);
        if (ps != null) {
            return ps;
        }
        List<String> conds = new ArrayList<>();
        if (target.sourceId() != null) {
            conds.add(quote(target.sourceId()) + "=?");
        }
        conds.add(quote(schema.column(schema.primaryKeyIndex()).name()) + "=?");
        String sql = "DELETE FROM " + quote(table) + " WHERE " + String.join(" AND ", conds);
        ps = conn.prepareStatement(sql);
        stmts.put(key, ps);
        return ps;
    }

    private static String questionMarks(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append('?');
        }
        return sb.toString();
    }
}
