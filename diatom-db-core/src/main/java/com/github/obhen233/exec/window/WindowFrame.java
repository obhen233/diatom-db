package com.github.obhen233.exec.window;

import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.exec.Values;
import com.github.obhen233.sql.ast.WindowSpec;
import com.github.obhen233.type.collation.Collation;

/**
 * 窗口帧边界求值（SQL99）：在已排序分区内为每一行计算帧 {@code [start, end)}（end 开区间）。
 * <p>
 * 帧规则：{@code ROWS} 为物理行偏移；{@code RANGE} 的 {@code CURRENT ROW} 取同级组
 * （peer group，ORDER BY 键全部相等），{@code n PRECEDING/n FOLLOWING} 仅在恰一个数值
 * ORDER BY 键上支持（按键值与当前行键值的差扫描区间），否则报错。
 * <p>
 * 默认帧：无 ORDER BY → 整分区；有 ORDER BY → {@code RANGE BETWEEN UNBOUNDED PRECEDING
 * AND CURRENT ROW}（含同级）。单边界简写（如 {@code ROWS 2 PRECEDING}）在 AST 中 end 为
 * null，此处归一化为 {@code CURRENT ROW}。
 */
public final class WindowFrame {

    private final int n;                     // 分区行数
    private final WindowSpec.Frame ast;      // 显式帧；null = 默认帧
    private final boolean hasOrderBy;
    private final Object[][] orderKeys;      // [row][orderItem] 已求值排序键
    private final Collation[] orderCollations;
    private final int[] peerStart;           // 同级组起点（含）
    private final int[] peerEnd;             // 同级组终点（不含）
    private final int[] peerRank;            // 同级组序号（1 起始，DENSE_RANK 用）
    private final boolean singleNumericKey;  // RANGE 数值偏移可用性
    private final double[] numericKeys;      // RANGE 二分用已排序数值键（全数值时非 null，升序）

    public WindowFrame(int n, WindowSpec.Frame ast, boolean hasOrderBy,
                       Object[][] orderKeys, Collation[] orderCollations) {
        if (n < 0) {
            throw new IllegalArgumentException("negative partition size");
        }
        this.n = n;
        this.ast = ast;
        this.hasOrderBy = hasOrderBy;
        this.orderKeys = orderKeys;
        this.orderCollations = orderCollations;
        this.singleNumericKey = hasOrderBy && n > 0 && orderKeys[0].length == 1;
        this.numericKeys = numericKeys();
        this.peerStart = new int[n];
        this.peerEnd = new int[n];
        this.peerRank = new int[n];
        if (n == 0) {
            return;
        }
        if (hasOrderBy) {
            int i = 0;
            int group = 1;
            while (i < n) {
                int j = i + 1;
                while (j < n && keysEqual(i, j)) {
                    j++;
                }
                for (int k = i; k < j; k++) {
                    peerStart[k] = i;
                    peerEnd[k] = j;
                    peerRank[k] = group;
                }
                group++;
                i = j;
            }
        } else {
            for (int k = 0; k < n; k++) {
                peerStart[k] = k;
                peerEnd[k] = k + 1;
                peerRank[k] = k + 1;
            }
        }
    }

    private boolean keysEqual(int i, int j) {
        Object[] a = orderKeys[i];
        Object[] b = orderKeys[j];
        for (int k = 0; k < a.length; k++) {
            if (!Values.equals(a[k], b[k], orderCollations[k])) {
                return false;
            }
        }
        return true;
    }

    /**
     * RANGE 数值偏移二分的排序键数组：单数值键且分区全部键均为数值（Long/Double、非 NaN）时
     * 返回升序 double[]（分区已按 ORDER BY 排序）；否则返回 null（回退线性扫描，保 null/非数值行为）。
     */
    private double[] numericKeys() {
        if (!singleNumericKey || n == 0) {
            return null;
        }
        double[] vals = new double[n];
        for (int i = 0; i < n; i++) {
            Object k = orderKeys[i][0];
            if (k == null || !(k instanceof Long) && !(k instanceof Double)) {
                return null;
            }
            double v = ((Number) k).doubleValue();
            if (Double.isNaN(v)) {
                return null; // NaN 比较语义特殊，回退线性以保精确行为
            }
            vals[i] = v;
        }
        return vals;
    }

    /** 行 pos 的同级组起点（含）；无 ORDER BY 时 = pos。 */
    public int peerStart(int pos) {
        return peerStart[pos];
    }

    /** 行 pos 的同级组终点（不含）；无 ORDER BY 时 = pos + 1。 */
    public int peerEnd(int pos) {
        return peerEnd[pos];
    }

    /** 行 pos 的同级组序号（1 起始，DENSE_RANK）；无 ORDER BY 时 = pos + 1。 */
    public int peerRank(int pos) {
        return peerRank[pos];
    }

    /** 返回 {@code {start, end}}（end 开区间），已夹取到分区范围。 */
    public int[] bounds(int pos) {
        return bounds(pos, new int[2]);
    }

    /** 同 {@link #bounds(int)}，结果写入 {@code out} 并返回（避免每行分配数组）。 */
    public int[] bounds(int pos, int[] out) {
        if (pos < 0 || pos >= n) {
            throw new IndexOutOfBoundsException("row " + pos + " out of partition");
        }
        if (ast == null) {
            if (!hasOrderBy) {
                out[0] = 0;
                out[1] = n;
                return out;
            }
            out[0] = 0;
            out[1] = peerEnd[pos];
            return out;
        }
        WindowSpec.Frame.Bound start = ast.start;
        WindowSpec.Frame.Bound end = ast.end;
        if (end == null) {
            end = new WindowSpec.Frame.Bound(WindowSpec.Frame.BoundType.CURRENT_ROW, 0);
        }
        int s = boundStart(pos, start);
        int e = boundEnd(pos, end);
        if (s < 0) {
            s = 0;
        }
        if (e > n) {
            e = n;
        }
        if (s > e) {
            s = e;
        }
        out[0] = s;
        out[1] = e;
        return out;
    }

    private int boundStart(int pos, WindowSpec.Frame.Bound b) {
        switch (b.type) {
            case UNBOUNDED_PRECEDING:
                return 0;
            case UNBOUNDED_FOLLOWING:
                return n;
            case CURRENT_ROW:
                return ast.unit == WindowSpec.Frame.Unit.RANGE ? peerStart[pos] : pos;
            case N_PRECEDING:
                return ast.unit == WindowSpec.Frame.Unit.RANGE
                        ? lowerBound(pos, -b.n) : Math.max(0, pos - (int) b.n);
            case N_FOLLOWING:
                return ast.unit == WindowSpec.Frame.Unit.RANGE
                        ? upperBound(pos, b.n) : Math.min(n, pos + (int) b.n);
            default:
                return 0;
        }
    }

    private int boundEnd(int pos, WindowSpec.Frame.Bound b) {
        switch (b.type) {
            case UNBOUNDED_FOLLOWING:
                return n;
            case UNBOUNDED_PRECEDING:
                return 0;
            case CURRENT_ROW:
                return ast.unit == WindowSpec.Frame.Unit.RANGE ? peerEnd[pos] : pos + 1;
            case N_FOLLOWING:
                return ast.unit == WindowSpec.Frame.Unit.RANGE
                        ? upperBound(pos, b.n) : Math.min(n, pos + (int) b.n + 1);
            case N_PRECEDING:
                return ast.unit == WindowSpec.Frame.Unit.RANGE
                        ? lowerBound(pos, -b.n) : Math.max(0, pos - (int) b.n + 1);
            default:
                return n;
        }
    }

    /**
     * RANGE 下界：第一个键值 {@code >= key[pos] + off} 的索引（分区已排序 → 二分）。
     * {@code off < 0} 表示 PRECEDING（往回减），{@code off > 0} 表示 FOLLOWING。
     */
    private int lowerBound(int pos, long off) {
        requireNumericRange();
        double target = Values.toDouble(orderKeys[pos][0]) + off;
        if (numericKeys != null) {
            return lowerBoundBinary(numericKeys, target);
        }
        for (int i = 0; i < n; i++) {
            if (Values.toDouble(orderKeys[i][0]) >= target) {
                return i;
            }
        }
        return n;
    }

    /** RANGE 上界：第一个键值 {@code > key[pos] + off} 的索引（分区已排序 → 二分）。 */
    private int upperBound(int pos, long off) {
        requireNumericRange();
        double target = Values.toDouble(orderKeys[pos][0]) + off;
        if (numericKeys != null) {
            return upperBoundBinary(numericKeys, target);
        }
        for (int i = 0; i < n; i++) {
            if (Values.toDouble(orderKeys[i][0]) > target) {
                return i;
            }
        }
        return n;
    }

    /** 二分下界：第一个 {@code a[i] >= target} 的索引（a 非降序）。 */
    private static int lowerBoundBinary(double[] a, double target) {
        int lo = 0;
        int hi = a.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (a[mid] < target) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /** 二分上界：第一个 {@code a[i] > target} 的索引（a 非降序）。 */
    private static int upperBoundBinary(double[] a, double target) {
        int lo = 0;
        int hi = a.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (a[mid] <= target) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private void requireNumericRange() {
        if (!singleNumericKey) {
            throw new SqlExecException(
                    "RANGE with n PRECEDING/FOLLOWING requires exactly one numeric ORDER BY column");
        }
        if (orderKeys[0][0] != null && !(orderKeys[0][0] instanceof Number)) {
            throw new SqlExecException(
                    "RANGE with n PRECEDING/FOLLOWING requires a numeric ORDER BY column");
        }
    }
}
