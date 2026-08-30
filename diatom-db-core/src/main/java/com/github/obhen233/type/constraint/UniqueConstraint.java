package com.github.obhen233.type.constraint;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * UNIQUE 唯一约束（P26）：列集合（单列或复合）取值在表内唯一。
 * <p>
 * NULL 语义对齐 MySQL：约束列中任一列为 NULL 时跳过唯一性校验（NULL 不相等于 NULL，
 * 故唯一列允许多个 NULL）。由执行器 {@code ConstraintManager} 在插入/更新时强制。
 */
public final class UniqueConstraint {

    private final List<String> columns;

    public UniqueConstraint(List<String> columns) {
        if (columns == null || columns.isEmpty()) {
            throw new IllegalArgumentException("unique columns must be non-null/non-empty");
        }
        this.columns = Collections.unmodifiableList(new ArrayList<>(columns));
    }

    public UniqueConstraint(String singleColumn) {
        this(Collections.singletonList(singleColumn));
    }

    /** 参与唯一性判定的列名列表（规范化小写，≥1 列）。 */
    public List<String> columns() {
        return columns;
    }

    @Override
    public String toString() {
        return "UNIQUE (" + String.join(", ", columns) + ')';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof UniqueConstraint)) {
            return false;
        }
        UniqueConstraint u = (UniqueConstraint) o;
        return columns.equals(u.columns);
    }

    @Override
    public int hashCode() {
        return columns.hashCode();
    }
}
