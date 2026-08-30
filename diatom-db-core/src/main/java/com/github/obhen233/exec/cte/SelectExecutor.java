package com.github.obhen233.exec.cte;

import com.github.obhen233.exec.QueryResult;
import com.github.obhen233.sql.ast.SelectStmt;

/**
 * SELECT 执行回调（SQL99 P31 递归 CTE）：Executor 把「执行一个 SELECT 并返回物化结果」
 * 的能力注入 {@link RecursiveCteOp}，用于执行锚点与递归项。锚点/递归项在解析器已限定
 * 为 SelectStmt（非 WITH 嵌套），故可安全重入执行。
 */
@FunctionalInterface
public interface SelectExecutor {

    /** 执行 SELECT 并返回物化结果。 */
    QueryResult execute(SelectStmt select);
}
