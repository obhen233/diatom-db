package com.github.obhen233.exec.window;

import com.github.obhen233.exec.ExprEvaluator;
import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.TupleSchema;
import com.github.obhen233.exec.Values;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.StarExpr;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.collation.Collation;
import com.github.obhen233.type.collation.Collations;

import java.util.List;
import java.util.Map;

/**
 * 窗口函数求值（SQL99 P31）：在已排序分区内，针对某行位置与帧区间求单个窗口函数值。
 * <p>
 * 三类：排名（ROW_NUMBER/RANK/DENSE_RANK/PERCENT_RANK/CUME_DIST/NTILE）、
 * 聚合作窗口（SUM/AVG/COUNT/MIN/MAX，对帧内行聚合）、取值（LAG/LEAD/FIRST_VALUE/
 * LAST_VALUE/NTH_VALUE）。
 * <p>
 * 排名函数无需参数且忽略帧；LAG/LEAD 按分区位置偏移（默认 1，可带默认值）；
 * FIRST_VALUE/LAST_VALUE/NTH_VALUE 取帧内第 1/最后/第 n 行（NULL 参与）。
 */
public final class WindowFunctions {

    private WindowFunctions() {
    }

    /** 是否窗口专属函数（排名/取值类，非标量/聚合）。 */
    public static boolean isWindowOnly(String name) {
        switch (name) {
            case "ROW_NUMBER":
            case "RANK":
            case "DENSE_RANK":
            case "PERCENT_RANK":
            case "CUME_DIST":
            case "NTILE":
            case "LAG":
            case "LEAD":
            case "FIRST_VALUE":
            case "LAST_VALUE":
            case "NTH_VALUE":
                return true;
            default:
                return false;
        }
    }

    /** 是否聚合函数作窗口（SUM/AVG/COUNT/MIN/MAX）。 */
    public static boolean isAggregateWindow(String name) {
        switch (name) {
            case "SUM":
            case "AVG":
            case "COUNT":
            case "MIN":
            case "MAX":
                return true;
            default:
                return false;
        }
    }

    /**
     * 求单个窗口函数值。
     *
     * @param name      窗口函数名（已大写）
     * @param args      函数参数表达式
     * @param partition 已排序分区（按 ORDER BY 键）
     * @param pos       当前行在分区内的位置
     * @param frame     {@code [start, end)} 帧区间
     * @param wf        帧/同级组信息
     */
    public static Object eval(String name, List<Expression> args, List<Tuple> partition,
                              int pos, int[] frame, WindowFrame wf,
                              Map<String, Expression> aliases) {
        switch (name) {
            case "ROW_NUMBER":
                requireArgs(name, args, 0);
                return (long) (pos + 1);
            case "RANK":
                requireArgs(name, args, 0);
                return (long) (wf.peerStart(pos) + 1);
            case "DENSE_RANK": {
                requireArgs(name, args, 0);
                return (long) wf.peerRank(pos); // O(1)：同级组序号预计算（#20）
            }
            case "PERCENT_RANK": {
                requireArgs(name, args, 0);
                int n = partition.size();
                if (n <= 1) {
                    return 0.0;
                }
                return (double) wf.peerStart(pos) / (n - 1);
            }
            case "CUME_DIST": {
                requireArgs(name, args, 0);
                int n = partition.size();
                if (n == 0) {
                    return 0.0;
                }
                return (double) wf.peerEnd(pos) / n;
            }
            case "NTILE": {
                requireArgs(name, args, 1);
                Object k = ExprEvaluator.eval(args.get(0), partition.get(pos), aliases);
                if (k == null) {
                    return null;
                }
                long buckets = ((Number) k).longValue();
                if (buckets <= 0) {
                    throw new SqlExecException("NTILE argument must be a positive integer");
                }
                // #45：标准 NTILE 分布——k>=n 时每行独立一桶（1..n，多余桶空）；
                // 否则 base=n/k、rem=n%k：前 rem 桶各 base+1 行、余桶 base 行（大桶在前）。
                int n = partition.size();
                long bucket;
                if (buckets >= n) {
                    bucket = pos + 1L;
                } else {
                    long base = n / buckets;
                    long rem = n % buckets;
                    long wide = rem * (base + 1L);
                    if (pos < wide) {
                        bucket = pos / (base + 1L) + 1;
                    } else {
                        bucket = rem + (pos - wide) / base + 1;
                    }
                }
                return bucket > buckets ? buckets : bucket;
            }
            case "LAG":
            case "LEAD": {
                if (args.size() < 1 || args.size() > 3) {
                    throw new SqlExecException(name + " expects 1 to 3 arguments");
                }
                int offset = 1;
                Object def = null;
                if (args.size() >= 2) {
                    Object o = ExprEvaluator.eval(args.get(1), partition.get(pos), aliases);
                    if (o == null) {
                        throw new SqlExecException(name + " offset must be non-null");
                    }
                    offset = ((Number) o).intValue();
                }
                if (args.size() == 3) {
                    def = ExprEvaluator.eval(args.get(2), partition.get(pos), aliases);
                }
                int target = "LAG".equals(name) ? pos - offset : pos + offset;
                if (target < 0 || target >= partition.size()) {
                    return def;
                }
                return ExprEvaluator.eval(args.get(0), partition.get(target), aliases);
            }
            case "FIRST_VALUE":
                requireArgs(name, args, 1);
                if (frame[0] >= frame[1]) {
                    return null;
                }
                return ExprEvaluator.eval(args.get(0), partition.get(frame[0]), aliases);
            case "LAST_VALUE":
                requireArgs(name, args, 1);
                if (frame[0] >= frame[1]) {
                    return null;
                }
                return ExprEvaluator.eval(args.get(0), partition.get(frame[1] - 1), aliases);
            case "NTH_VALUE": {
                requireArgs(name, args, 2);
                Object k = ExprEvaluator.eval(args.get(1), partition.get(pos), aliases);
                if (k == null) {
                    return null;
                }
                long nth = ((Number) k).longValue();
                long idx = frame[0] + nth - 1;
                if (nth <= 0 || idx >= frame[1]) {
                    return null;
                }
                return ExprEvaluator.eval(args.get(0), partition.get((int) idx), aliases);
            }
            case "SUM":
            case "AVG":
            case "COUNT":
            case "MIN":
            case "MAX":
                return aggregate(name, args, partition, frame, aliases);
            default:
                throw new SqlExecException("unsupported window function: " + name);
        }
    }

    // ==================== 聚合作窗口 ====================

    private static Object aggregate(String name, List<Expression> args, List<Tuple> partition,
                                    int[] frame, Map<String, Expression> aliases) {
        Expression arg = null;
        boolean countStar = false;
        if (name.equals("COUNT")) {
            if (args.size() == 1 && args.get(0) instanceof StarExpr) {
                countStar = true;
            } else if (args.size() == 1) {
                arg = args.get(0);
            } else {
                throw new SqlExecException("COUNT expects 1 argument");
            }
        } else {
            if (args.size() != 1) {
                throw new SqlExecException(name + " expects 1 argument");
            }
            arg = args.get(0);
        }
        switch (name) {
            case "COUNT": {
                if (countStar) {
                    return (long) (frame[1] - frame[0]);
                }
                long cnt = 0;
                for (int i = frame[0]; i < frame[1]; i++) {
                    if (ExprEvaluator.eval(arg, partition.get(i), aliases) != null) {
                        cnt++;
                    }
                }
                return cnt;
            }
            case "SUM": {
                long sumL = 0;
                double sumD = 0;
                boolean hasDouble = false;
                for (int i = frame[0]; i < frame[1]; i++) {
                    Object v = ExprEvaluator.eval(arg, partition.get(i), aliases);
                    if (v == null) {
                        continue;
                    }
                    if (v instanceof Double) {
                        hasDouble = true;
                        sumD += (Double) v;
                    } else {
                        sumL += ((Number) v).longValue();
                    }
                }
                if (hasDouble) {
                    return sumD + sumL;
                }
                return sumL;
            }
            case "AVG": {
                long cnt = 0;
                double sum = 0;
                for (int i = frame[0]; i < frame[1]; i++) {
                    Object v = ExprEvaluator.eval(arg, partition.get(i), aliases);
                    if (v == null) {
                        continue;
                    }
                    cnt++;
                    sum += Values.toDouble(v);
                }
                return cnt == 0 ? null : sum / cnt;
            }
            case "MIN":
            case "MAX": {
                boolean min = name.equals("MIN");
                Collation col = collationOf(arg, partition, frame[0]);
                Object best = null;
                for (int i = frame[0]; i < frame[1]; i++) {
                    Object v = ExprEvaluator.eval(arg, partition.get(i), aliases);
                    if (v == null) {
                        continue;
                    }
                    if (best == null) {
                        best = v;
                    } else {
                        int c = Values.compare(v, best, col);
                        if ((min && c < 0) || (!min && c > 0)) {
                            best = v;
                        }
                    }
                }
                return best;
            }
            default:
                throw new SqlExecException("unsupported aggregate window function: " + name);
        }
    }

    /**
     * 批量求聚合作窗口值（#29 P1）：对分区内每行一次性计算聚合窗口值，替代逐行对帧
     * for 循环重算（默认累积帧/整分区帧下 O(n²)）。
     * <p>
     * 帧边界 {@code [s,e)} 随行号单调不减（ROWS 物理偏移 / RANGE 排序键单调，bounds()
     * 已夹取），故数值聚合用前缀和区间差（O(1)/行），MIN/MAX 用单调队列滑动窗口——
     * 整体 O(n)（每行参数只求值一次，替代每行×每帧重复求值）。
     *
     * @return 每分区行的聚合窗口值（与 {@code partition} 同序）。
     */
    public static Object[] evalAggregate(String name, List<Expression> args, List<Tuple> partition,
                                         WindowFrame wf, Map<String, Expression> aliases) {
        int n = partition.size();
        Object[] out = new Object[n];
        if (n == 0) {
            return out;
        }
        boolean countStar = false;
        Expression arg = null;
        if (name.equals("COUNT")) {
            if (args.size() == 1 && args.get(0) instanceof StarExpr) {
                countStar = true;
            } else if (args.size() == 1) {
                arg = args.get(0);
            } else {
                throw new SqlExecException("COUNT expects 1 argument");
            }
        } else {
            if (args.size() != 1) {
                throw new SqlExecException(name + " expects 1 argument");
            }
            arg = args.get(0);
        }
        int[] f = new int[2];
        if (countStar) {
            for (int i = 0; i < n; i++) {
                wf.bounds(i, f);
                out[i] = (long) (f[1] - f[0]);
            }
            return out;
        }
        // 每行参数值只求值一次（O(n)，替代每行×每帧重复求值）
        Object[] vals = new Object[n];
        for (int i = 0; i < n; i++) {
            vals[i] = ExprEvaluator.eval(arg, partition.get(i), aliases);
        }
        switch (name) {
            case "COUNT":
                return countWindow(vals, wf, out, f);
            case "SUM":
                return sumWindow(vals, wf, out, f);
            case "AVG":
                return avgWindow(vals, wf, out, f);
            case "MIN":
            case "MAX": {
                Collation col = collationOf(arg, partition, 0);
                return minMaxWindow(name.equals("MIN"), vals, col, wf, out, f);
            }
            default:
                throw new SqlExecException("unsupported aggregate window function: " + name);
        }
    }

    /** COUNT(col)：帧内非 NULL 计数（前缀和）。 */
    private static Object[] countWindow(Object[] vals, WindowFrame wf, Object[] out, int[] f) {
        int n = vals.length;
        int[] pref = new int[n + 1];
        for (int i = 0; i < n; i++) {
            pref[i + 1] = pref[i] + (vals[i] == null ? 0 : 1);
        }
        for (int i = 0; i < n; i++) {
            wf.bounds(i, f);
            out[i] = (long) (pref[f[1]] - pref[f[0]]);
        }
        return out;
    }

    /** SUM：前缀和（Long 部分 / Double 部分 / Double 数量），帧值 = 区间差。 */
    private static Object[] sumWindow(Object[] vals, WindowFrame wf, Object[] out, int[] f) {
        int n = vals.length;
        long[] prefL = new long[n + 1];
        double[] prefD = new double[n + 1];
        int[] prefDbl = new int[n + 1];
        for (int i = 0; i < n; i++) {
            Object v = vals[i];
            prefL[i + 1] = prefL[i];
            prefD[i + 1] = prefD[i];
            prefDbl[i + 1] = prefDbl[i];
            if (v instanceof Double) {
                prefD[i + 1] += (Double) v;
                prefDbl[i + 1] += 1;
            } else if (v != null) {
                prefL[i + 1] += ((Number) v).longValue();
            }
        }
        for (int i = 0; i < n; i++) {
            wf.bounds(i, f);
            long sumL = prefL[f[1]] - prefL[f[0]];
            double sumD = prefD[f[1]] - prefD[f[0]];
            boolean hasDouble = prefDbl[f[1]] - prefDbl[f[0]] > 0;
            // 注意：不能写三元 hasDouble ? sumD + sumL : sumL——long/double 提升会宽化整数和
            if (hasDouble) {
                out[i] = sumD + sumL;
            } else {
                out[i] = sumL;
            }
        }
        return out;
    }

    /** AVG：前缀和（Values.toDouble）+ 非 NULL 计数；空帧/全 NULL 返回 null。 */
    private static Object[] avgWindow(Object[] vals, WindowFrame wf, Object[] out, int[] f) {
        int n = vals.length;
        double[] pref = new double[n + 1];
        int[] prefCnt = new int[n + 1];
        for (int i = 0; i < n; i++) {
            Object v = vals[i];
            pref[i + 1] = pref[i];
            prefCnt[i + 1] = prefCnt[i];
            if (v != null) {
                pref[i + 1] += Values.toDouble(v);
                prefCnt[i + 1] += 1;
            }
        }
        for (int i = 0; i < n; i++) {
            wf.bounds(i, f);
            int cnt = prefCnt[f[1]] - prefCnt[f[0]];
            out[i] = cnt == 0 ? null : (pref[f[1]] - pref[f[0]]) / cnt;
        }
        return out;
    }

    /**
     * MIN/MAX：单调队列滑动窗口（#29 P1）。帧边界 [s,e) 随行号单调不减，
     * 新行从队尾入队（弹出被新值支配的旧候选）、离开窗口的索引从队头出队，
     * 队头即当前帧极值。NULL 不入队；空帧/全 NULL 返回 null。
     */
    private static Object[] minMaxWindow(boolean min, Object[] vals, Collation col,
                                         WindowFrame wf, Object[] out, int[] f) {
        int n = vals.length;
        int[] deq = new int[n];
        int head = 0;
        int tail = 0;    // deq[head..tail)
        int added = 0;   // 已入队扫描到的索引（帧 end 单调不减，无需回退）
        for (int i = 0; i < n; i++) {
            wf.bounds(i, f);
            int s = f[0];
            int e = f[1];
            while (added < e) {
                Object v = vals[added];
                if (v != null) {
                    while (tail > head) {
                        Object back = vals[deq[tail - 1]];
                        int c = Values.compare(v, back, col);
                        boolean dominated = min ? c <= 0 : c >= 0;
                        if (!dominated) {
                            break;
                        }
                        tail--;
                    }
                    deq[tail++] = added;
                }
                added++;
            }
            while (head < tail && deq[head] < s) {
                head++;
            }
            out[i] = head < tail ? vals[deq[head]] : null;
        }
        return out;
    }

    /** MIN/MAX 参数列排序规则（P14）：列引用 → 来源列 collation；否则默认二进制。 */
    private static Collation collationOf(Expression e, List<Tuple> partition, int i) {
        if (e instanceof ColumnRefExpr) {
            ColumnRefExpr ref = (ColumnRefExpr) e;
            TupleSchema schema = partition.get(i).schema();
            int idx = ref.table() != null ? schema.indexOf(ref.table(), ref.column())
                    : schema.indexOfColumn(ref.column());
            if (idx >= 0 && schema.col(idx).collation != null) {
                return schema.col(idx).collation;
            }
        }
        return Collations.binary(CharsetCodec.DEFAULT_CHARSET);
    }

    private static void requireArgs(String name, List<Expression> args, int n) {
        if (args.size() != n) {
            throw new SqlExecException(name + " expects " + n + " argument(s), got " + args.size());
        }
    }
}
