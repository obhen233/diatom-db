package com.github.obhen233.sql.opt;

import com.github.obhen233.sql.TokenType;
import com.github.obhen233.sql.ast.BinaryExpr;
import com.github.obhen233.sql.ast.Expression;

/**
 * 代价模型（P17）：基于估计行数的简单 I/O+CPU 代价，全部用 long 累加避免浮点误差。
 * <p>
 * 单位抽象为「行处理量」：全表扫描 = 行数；主键点查 ≈ 1；哈希连接 = build + probe；
 * 索引嵌套循环 ≈ 外层行数 + 内层行数（每行探针近似点查）；嵌套循环 = 外 × 内。
 */
public final class CostModel {

    private CostModel() {
    }

    /** 全表扫描代价（行）。 */
    public static long scan(long rows) {
        return Math.max(1L, rows);
    }

    /** 主键点查代价（索引探针 ≈ 1 次 I/O）。 */
    public static long pointGet() {
        return 1L;
    }

    /** 哈希连接：build 一侧全读 + probe 一侧全读。 */
    public static long hashJoin(long buildRows, long probeRows) {
        return Math.max(1L, buildRows) + Math.max(1L, probeRows);
    }

    /** 索引嵌套循环连接：外层逐行 + 每行一次主键探针。 */
    public static long indexNestedLoopJoin(long outerRows, long innerRows) {
        return Math.max(1L, outerRows) + Math.max(1L, innerRows);
    }

    /** 嵌套循环连接（交叉 / 非等值）：外 × 内全组合。 */
    public static long nestedLoopJoin(long outerRows, long innerRows) {
        return Math.max(1L, outerRows) * Math.max(1L, innerRows);
    }

    /**
     * 过滤选择性估计：无统计时按运算符粗略假设（EQ 0.1、其它比较 0.2、其余 0.5）。
     * 用于下推过滤后的行数收缩估计（仅估算，非执行期语义）。
     */
    public static double selectivity(Expression predicate) {
        return selectivity(predicate, null);
    }

    /**
     * B5-1 #20：过滤选择性——EQ 且列去重值数（NDV）已知时用 {@code 1/NDV}（比默认 0.1 更准，
     * 高基数列过滤更激进、低基数列不过度收缩；{@code ndv >= 1} 故 {@code 1/NDV <= 1}）；
     * 其余回退无统计启发 {@link #selectivity(Expression)}。
     */
    public static double selectivity(Expression predicate, Long ndv) {
        if (predicate instanceof BinaryExpr && ndv != null && ndv > 0L
                && ((BinaryExpr) predicate).op() == TokenType.EQ) {
            return 1.0 / ndv;
        }
        if (predicate instanceof BinaryExpr) {
            return ((BinaryExpr) predicate).op() == TokenType.EQ ? 0.1 : 0.2;
        }
        return 0.5;
    }
}
