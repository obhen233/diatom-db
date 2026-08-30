package com.github.obhen233.web;

import com.github.obhen233.exec.Executor;
import com.github.obhen233.exec.SessionState;
import com.github.obhen233.sql.Parser;
import com.github.obhen233.sql.ast.SelectStmt;
import com.github.obhen233.sql.ast.Statement;
import com.github.obhen233.sql.opt.PlanPrinter;
import com.github.obhen233.sql.opt.Planner;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * P12 Web SQL 工具：EXPLAIN 控制器（POST /api/explain）。
 * <p>
 * 仅做语法解析并返回 AST 缩进树（{@code AstNode.toStringTree()}）——不执行 SQL；
 * 对 SELECT 额外生成 CBO 物理计划（P17 {@link Planner}/{@link PlanPrinter}）放进
 * {@code plan} 字段。错误时携带行列号。
 * <p>
 * P34 由静态改实例：持 {@link Executor} 以便规划时携带当前库与信息模式。
 */
public final class ExplainController {

    private final Executor executor;

    public ExplainController(Executor executor) {
        this.executor = executor;
    }

    /**
     * 解析 SQL → {@code ok, tree[, plan][, line, col, error]}。
     * plan 生成失败不使 ok 变 false（AST 树仍有效，计划失败如实带 warning）。
     */
    public Map<String, Object> explain(QueryRequest request, SessionState session) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            Statement stmt = Parser.parse(request.getSql());
            out.put("ok", true);
            out.put("tree", stmt.toStringTree());
            if (stmt instanceof SelectStmt) {
                try {
                    // P34：请求携带 database 时限定到该库（与 /api/query 同语义）
                    if (session != null && request.getDatabase() != null && !request.getDatabase().isEmpty()) {
                        session.setCurrentDatabase(request.getDatabase());
                    }
                    Planner planner = new Planner(executor.engine(), null,
                            session == null ? null : session.currentDatabase(), executor.infoSchema());
                    out.put("plan", PlanPrinter.format(planner.plan((SelectStmt) stmt)));
                } catch (RuntimeException pe) {
                    out.put("planError", pe.getMessage() == null ? pe.toString() : pe.getMessage());
                }
            }
        } catch (RuntimeException e) {
            out.put("ok", false);
            out.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
        }
        return out;
    }

    /** 兼容匿名会话（无认证头时）。 */
    public Map<String, Object> explain(QueryRequest request) {
        return explain(request, null);
    }
}
