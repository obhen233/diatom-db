package com.github.obhen233.web;

import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.TransactionalEngine;
import com.github.obhen233.exec.Executor;
import com.github.obhen233.exec.QueryResult;
import com.github.obhen233.exec.SessionState;
import com.github.obhen233.sql.SqlParseException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P12 Web SQL 工具：查询控制器（POST /api/query）。
 * <p>
 * 无状态：每次请求独立执行 SQL，成功后若引擎仍处事务中（如 SQL 只发了 BEGIN）
 * 主动 ROLLBACK，防止事务残留跨请求污染同一 EventLoop 线程上的后续执行。
 * 错误捕获：{@link SqlParseException} 携带行列号，其余 RuntimeException 只带消息。
 */
public final class QueryController {

    private final Executor executor;
    private final StorageEngine engine;

    public QueryController(Executor executor, StorageEngine engine) {
        this.executor = executor;
        this.engine = engine;
    }

    /**
     * 执行 SQL 并整理为 JSON 友好的 Map。
     * <p>
     * 成功：{@code ok=true, message, affectedRows, isQuery, columns, types, rows,
     * truncated, costMs}；SELECT 的 rows 为 List&lt;List&lt;Object&gt;&gt;（byte[] 由
     * Json 序列化为 Base64）。失败：{@code ok=false, error[, line, col], costMs}。
     */
    public Map<String, Object> execute(QueryRequest request) {
        return execute(request, new SessionState()); // 匿名会话（无认证头）
    }

    /** P13 带会话执行：SQL 在绑定该会话状态的上下文内执行（认证用户/RLS/脱敏生效）。 */
    public Map<String, Object> execute(QueryRequest request, SessionState session) {
        long start = System.nanoTime();
        try {
            // P34：多库目标库（null/空 = 默认根库），把裸表名限定到该库
            if (request.getDatabase() != null && !request.getDatabase().isEmpty()) {
                session.setCurrentDatabase(request.getDatabase());
            }
            QueryResult r = executor.runInSession(session, () -> executor.execute(request.getSql()));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("message", r.message());
            out.put("affectedRows", r.affectedRows());
            boolean isQuery = !r.columns().isEmpty();
            out.put("isQuery", isQuery);
            if (isQuery) {
                out.put("columns", r.columns());
                out.put("types", r.types());
                List<Object[]> all = r.rows();
                int cap = request.getMaxRows() > 0 ? request.getMaxRows() : Integer.MAX_VALUE;
                boolean truncated = all.size() > cap;
                List<Object> rows = new ArrayList<>(Math.min(all.size(), cap));
                int n = Math.min(all.size(), cap);
                for (int i = 0; i < n; i++) {
                    Object[] src = all.get(i);
                    List<Object> row = new ArrayList<>(src.length);
                    java.util.Collections.addAll(row, src);
                    rows.add(row);
                }
                out.put("rows", rows);
                out.put("truncated", truncated);
            }
            out.put("costMs", cost(start));
            return out;
        } catch (SqlParseException e) {
            return error(start, e.getMessage(), e.line(), e.col(), e.getErrorCode());
        } catch (RuntimeException e) {
            return error(start, e.getMessage() == null ? e.toString() : e.getMessage(), null, null,
                    com.github.obhen233.type.errorcode.ErrorCodes.resolve(e));
        } finally {
            rollbackLeftover();
        }
    }

    private static long cost(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private static Map<String, Object> error(long start, String msg, Integer line, Integer col, int code) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("code", code);
        out.put("error", msg);
        if (line != null) {
            out.put("line", line);
        }
        if (col != null) {
            out.put("col", col);
        }
        out.put("costMs", cost(start));
        return out;
    }

    /** 事务残留清理：无状态请求语义，若本次执行遗留未提交事务则回滚。 */
    private void rollbackLeftover() {
        try {
            if (engine instanceof TransactionalEngine && ((TransactionalEngine) engine).inTransaction()) {
                ((TransactionalEngine) engine).rollback();
            }
        } catch (Exception ignore) {
            // 清理失败不影响本次响应
        }
    }
}
