package com.github.obhen233.sql.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 窗口规格（SQL99 OVER 子句）：{@code OVER ([PARTITION BY expr,...] [ORDER BY item,...] [frame])}。
 * <p>
 * P31：partitionBy / orderBy 均可为空；frame 可为 null（执行期按默认帧：无 ORDER BY →
 * 整分区；有 ORDER BY → RANGE 到当前行含同级）。帧边界支持 {@code ROWS/RANGE} 与
 * {@code UNBOUNDED|n PRECEDING|CURRENT ROW|n FOLLOWING|UNBOUNDED FOLLOWING}。
 */
public final class WindowSpec extends AstNode {

    private final List<Expression> partitionBy;
    private final List<SelectStmt.OrderItem> orderBy;
    private final Frame frame; // 可为 null

    public WindowSpec(List<Expression> partitionBy, List<SelectStmt.OrderItem> orderBy, Frame frame) {
        this.partitionBy = partitionBy == null ? Collections.<Expression>emptyList()
                : new ArrayList<>(partitionBy);
        this.orderBy = orderBy == null ? Collections.<SelectStmt.OrderItem>emptyList()
                : new ArrayList<>(orderBy);
        this.frame = frame;
    }

    public List<Expression> partitionBy() {
        return partitionBy;
    }

    public List<SelectStmt.OrderItem> orderBy() {
        return orderBy;
    }

    public Frame frame() {
        return frame;
    }

    /** 是否已指定帧（否则执行期按默认帧）。 */
    public boolean hasFrame() {
        return frame != null;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        if (!partitionBy.isEmpty()) {
            sb.append("PARTITION BY ").append(join(partitionBy, ", "));
        }
        if (!orderBy.isEmpty()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append("ORDER BY ").append(join(orderBy, ", "));
        }
        if (frame != null) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(frame);
        }
        return sb.toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("WindowSpec\n");
        appendTreeList(sb, depth, partitionBy);
        appendTreeList(sb, depth, orderBy);
        if (frame != null) {
            frame.appendTree(sb, depth + 1);
        }
    }

    /** 窗口帧：{@code ROWS/RANGE} 的起始与结束边界（SQL99 帧语法）。 */
    public static final class Frame extends AstNode {

        /** 帧单位：物理行（ROWS）或值域（RANGE）。 */
        public enum Unit { ROWS, RANGE }

        /** 帧边界类型。 */
        public enum BoundType {
            UNBOUNDED_PRECEDING, N_PRECEDING, CURRENT_ROW, N_FOLLOWING, UNBOUNDED_FOLLOWING
        }

        /** 单个帧边界。 */
        public static final class Bound {
            public final BoundType type;
            public final long n; // N_PRECEDING / N_FOLLOWING 的偏移量

            public Bound(BoundType type, long n) {
                this.type = type;
                this.n = n;
            }

            @Override
            public String toString() {
                switch (type) {
                    case UNBOUNDED_PRECEDING:
                        return "UNBOUNDED PRECEDING";
                    case UNBOUNDED_FOLLOWING:
                        return "UNBOUNDED FOLLOWING";
                    case CURRENT_ROW:
                        return "CURRENT ROW";
                    case N_PRECEDING:
                        return n + " PRECEDING";
                    case N_FOLLOWING:
                        return n + " FOLLOWING";
                    default:
                        return type.toString();
                }
            }
        }

        public final Unit unit;
        public final Bound start; // 可为 null（默认起始）
        public final Bound end;   // 可为 null（默认结束）

        public Frame(Unit unit, Bound start, Bound end) {
            this.unit = unit;
            this.start = start;
            this.end = end;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder(unit.name()).append(' ');
            if (start != null && end != null) {
                sb.append("BETWEEN ").append(start).append(" AND ").append(end);
            } else if (start != null) {
                sb.append(start);
            }
            return sb.toString();
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("Frame ").append(toString()).append('\n');
        }
    }
}
