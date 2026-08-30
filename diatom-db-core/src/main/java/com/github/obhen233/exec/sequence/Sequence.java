package com.github.obhen233.exec.sequence;

import com.github.obhen233.engine.SequenceData;
import com.github.obhen233.engine.SequenceStore;
import com.github.obhen233.exec.SqlExecException;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 序列对象（P23）：定义（start/increment/min/max/cycle）+ 运行时分配。
 * <p>
 * 递增非回绕序列用**批预取 + 先落盘水位再放行**：{@link #watermark} 是已持久化批次上界，
 * 任何发放值必须严格小于水位（{@code c < watermark}）；值跨过水位时先持久化下一批上界再发放。
 * 崩溃后从水位继续，已发出的值不重复分配（允许间隙）。
 * <p>
 * 回绕（{@code CYCLE}）与递减序列批次语义失效，退化为**逐值持久化**（正确性优先，此类序列少用）；
 * 崩溃窗口内可能重发上一个值——对 CYCLE 序列（值本就回绕复用）语义上可接受。
 * <p>
 * 非 {@code CYCLE} 序列耗尽（越过 max/min）抛 {@link SqlExecException}。
 * <p>
 * #55 溢出防护：max/min 近 {@code long} 边界时，{@code current + increment} 的推进可能溢出成负数。
 * 边界值（如 {@code Long.MAX_VALUE}）本身可正常发出一次，之后置 {@link #exhausted} 位，
 * 下次请求即报耗尽——绝不回绕发放负数；显式值抬水位在推进溢出时抛 {@link SqlExecException}。
 */
public final class Sequence {

    /** 批大小：每批预取并持久化水位的分配次数。 */
    private static final long BATCH = 100;

    private final String name;
    private final long start;
    private final long increment;
    private final long minValue;
    private final long maxValue;
    private final boolean cycle;
    private final boolean implicit;
    private final String column;
    private final SequenceStore store;

    /** 下一条待分配值。 */
    private final AtomicLong current = new AtomicLong();
    /** 已持久化水位（批次上界）；发放值必须 {@code current < watermark}。 */
    private final AtomicLong watermark = new AtomicLong();

    /** #55：非 CYCLE 序列在边界值（max/min 近 long 溢出、无法再推进）被服务后置位——下次请求报耗尽。 */
    private final AtomicBoolean exhausted = new AtomicBoolean();

    /** 从持久化快照恢复（水位= current，即上批上界）。 */
    public Sequence(SequenceData data, SequenceStore store) {
        this(data.name(), data.start(), data.increment(), data.minValue(), data.maxValue(),
                data.cycle(), data.implicit(), data.column(), data.current(), store);
    }

    /** 新建序列：current 初始为 start（水位同 start，首次分配即持久化首批）。 */
    public Sequence(String name, long start, long increment, long minValue, long maxValue,
                    boolean cycle, boolean implicit, String column, SequenceStore store) {
        this(name, start, increment, minValue, maxValue, cycle, implicit, column, start, store);
    }

    private Sequence(String name, long start, long increment, long minValue, long maxValue,
                     boolean cycle, boolean implicit, String column, long current, SequenceStore store) {
        if (name == null || store == null) {
            throw new IllegalArgumentException("name/store must be non-null");
        }
        this.name = name;
        this.start = start;
        this.increment = increment;
        this.minValue = minValue;
        this.maxValue = maxValue;
        this.cycle = cycle;
        this.implicit = implicit;
        this.column = column;
        this.store = store;
        this.current.set(current);
        this.watermark.set(current);
        // #55：恢复/新建时若当前值已是「无法再 +increment 推进」的边界，视为已耗尽，
        // 防止重启后从持久化水位（如 Long.MAX_VALUE）重发边界值。
        this.exhausted.set(!cycle && isExhaustedAtBoundary(current));
    }

    /** 取下一个值（并发安全；失败抛 SqlExecException，如非 CYCLE 序列耗尽）。 */
    public long nextValue() {
        while (true) {
            long c = current.get();
            checkBounds(c);
            if (cycle || increment < 0) {
                // 回绕/递减：批次失效，逐值持久化当前水位再发放
                store.persistSequence(snapshot(c));
            } else {
                ensureBatch();
            }
            long nxt = nextAfter(c);
            if (!current.compareAndSet(c, nxt)) {
                continue;
            }
            return c;
        }
    }

    /** 显式值抬升水位：{@code INSERT id=100} 时把下一条待分配值抬到 {@code max(水位, v)+increment}。 */
    public void noteExplicitValue(long v) {
        while (true) {
            long c = current.get();
            if (v < c) {
                return;
            }
            long newCurrent;
            try {
                newCurrent = Math.addExact(v, increment);
            } catch (ArithmeticException e) {
                // #55：显式值推进溢出（如 LONG_MAX 之后 +1）——如实上抛，绝不回绕成负数
                throw new SqlExecException("sequence '" + name + "': explicit value " + v
                        + " cannot advance beyond " + (increment > 0 ? Long.MAX_VALUE : Long.MIN_VALUE));
            }
            if (current.compareAndSet(c, newCurrent)) {
                watermark.set(newCurrent);
                store.persistSequence(snapshot(newCurrent));
                return;
            }
        }
    }

    /** 当前定义 + 指定水位 → 持久化快照。 */
    public SequenceData snapshot(long watermark) {
        return new SequenceData(name, start, increment, minValue, maxValue, cycle, watermark, implicit, column);
    }

    /** 当前水位（下一条待分配值），供 CURRVAL 校验用。 */
    public long peekCurrent() {
        return current.get();
    }

    public String name() {
        return name;
    }

    public long start() {
        return start;
    }

    public long increment() {
        return increment;
    }

    public long minValue() {
        return minValue;
    }

    public long maxValue() {
        return maxValue;
    }

    public boolean cycle() {
        return cycle;
    }

    public boolean implicit() {
        return implicit;
    }

    public String column() {
        return column;
    }

    // ==================== 分配 ====================

    /** 若当前值已跨过持久化水位，先持久化下一批上界再放行。 */
    private void ensureBatch() {
        while (true) {
            long w = watermark.get();
            long c = current.get();
            if (c < w) {
                return; // 值在已持久化批次内，直接发放
            }
            long end = endOfBatch(c);
            if (end <= c) {
                // 批次上界无法表示（max/min 近 long 溢出）：退化为逐值持久化
                store.persistSequence(snapshot(c));
                return;
            }
            if (watermark.compareAndSet(w, end)) {
                store.persistSequence(snapshot(end));
                return;
            }
        }
    }

    /** 从下一条待分配值 c 出发，计算本批上界 = 批内最后一个值之后的下一个值（越出 [min,max] 即耗尽边界）。 */
    private long endOfBatch(long c) {
        if (increment > 0) {
            long after = c + BATCH * increment;
            if (after > maxValue || after < c) {
                // 批次越过 max：上界 = max 之后（max+increment）；若溢出则返回 c 表示退化逐值
                long pastMax = maxValue + increment;
                return pastMax > maxValue ? pastMax : c;
            }
            return after;
        }
        long after = c + BATCH * increment;
        if (after < minValue || after > c) {
            long pastMin = minValue + increment;
            return pastMin < minValue ? pastMin : c;
        }
        return after;
    }

    /** 请求时检查：非 CYCLE 序列当前值越出 [min,max]（或边界值已发出、无法再推进）即耗尽抛错。 */
    private void checkBounds(long c) {
        if (cycle) {
            return;
        }
        if (exhausted.get()) {
            if (increment > 0) {
                throw new SqlExecException("nextval: sequence '" + name + "' exceeded its MAXVALUE " + maxValue);
            }
            throw new SqlExecException("nextval: sequence '" + name + "' below its MINVALUE " + minValue);
        }
        if (increment > 0 && c > maxValue) {
            throw new SqlExecException("nextval: sequence '" + name + "' exceeded its MAXVALUE " + maxValue);
        }
        if (increment < 0 && c < minValue) {
            throw new SqlExecException("nextval: sequence '" + name + "' below its MINVALUE " + minValue);
        }
    }

    /** 计算下一条（c + increment）。非 CYCLE 允许越出 [min,max]（由下次请求的 checkBounds 抛耗尽）。 */
    private long nextAfter(long c) {
        if (increment > 0) {
            if (c > maxValue) {
                return cycle ? minValue : c;
            }
            long n = c + increment;
            if (n < c) { // long 溢出（#55：边界值已发出，置耗尽位并停驻，绝不回绕成负数）
                if (cycle) {
                    return minValue;
                }
                exhausted.set(true);
                return c;
            }
            if (n > maxValue) {
                return cycle ? minValue : n;
            }
            return n;
        }
        if (c < minValue) {
            return cycle ? maxValue : c;
        }
        long n = c + increment;
        if (n > c) { // long 溢出（#55：边界值已发出，置耗尽位并停驻，绝不回绕成负数）
            if (cycle) {
                return maxValue;
            }
            exhausted.set(true);
            return c;
        }
        if (n < minValue) {
            return cycle ? maxValue : n;
        }
        return n;
    }

    /** #55：当前值 c 是否已是「无法再 +increment 推进」的边界（nextAfter 会溢出成负数）。 */
    private boolean isExhaustedAtBoundary(long c) {
        if (increment > 0) {
            return c > Long.MAX_VALUE - increment;
        }
        return c < Long.MIN_VALUE - increment;
    }
}
