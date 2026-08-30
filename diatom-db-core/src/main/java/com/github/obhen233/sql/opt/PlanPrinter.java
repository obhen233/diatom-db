package com.github.obhen233.sql.opt;

/**
 * 计划渲染（P17）：EXPLAIN 输出 —— 把计划树渲染为缩进文本（每行含节点类型 / 连接谓词 /
 * 主键列 / 估计行数 / 代价）。
 */
public final class PlanPrinter {

    private PlanPrinter() {
    }

    /** 计划树 → 缩进文本。 */
    public static String format(PlanNode plan) {
        return plan.toStringTree();
    }
}
