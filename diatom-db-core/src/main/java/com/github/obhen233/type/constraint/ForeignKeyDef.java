package com.github.obhen233.type.constraint;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * FOREIGN KEY 外键定义（P26）：{@code FOREIGN KEY (childCols) REFERENCES parent (refCols)
 * [ON DELETE action] [ON UPDATE action]}。
 * <p>
 * 引用完整性：子表插入/更新时校验父表存在对应引用键；父表删除/更新时按级联动作
 * （{@link FkAction}）处理子表。动作在 DML 同一事务内原子执行（配合 P9），级联递归有深度上限。
 */
public final class ForeignKeyDef {

    private final List<String> childColumns;
    private final String refTable;
    private final List<String> refColumns;
    private final FkAction onDelete;
    private final FkAction onUpdate;

    public ForeignKeyDef(List<String> childColumns, String refTable, List<String> refColumns,
                         FkAction onDelete, FkAction onUpdate) {
        if (childColumns == null || childColumns.isEmpty() || refTable == null
                || refColumns == null || refColumns.isEmpty()) {
            throw new IllegalArgumentException("fk child/ref columns and ref table must be non-null/non-empty");
        }
        if (childColumns.size() != refColumns.size()) {
            throw new IllegalArgumentException("fk child/ref column counts must match");
        }
        this.childColumns = Collections.unmodifiableList(new ArrayList<>(childColumns));
        this.refTable = refTable.toLowerCase(java.util.Locale.ROOT);
        this.refColumns = Collections.unmodifiableList(new ArrayList<>(refColumns));
        this.onDelete = onDelete != null ? onDelete : FkAction.RESTRICT;
        this.onUpdate = onUpdate != null ? onUpdate : FkAction.RESTRICT;
    }

    /** 子表外键列（规范化小写）。 */
    public List<String> childColumns() {
        return childColumns;
    }

    /** 被引用父表名（规范化小写）。 */
    public String refTable() {
        return refTable;
    }

    /** 父表引用列（规范化小写）。 */
    public List<String> refColumns() {
        return refColumns;
    }

    /** 父表删除时的级联动作（缺省 RESTRICT）。 */
    public FkAction onDelete() {
        return onDelete;
    }

    /** 父表更新时的级联动作（缺省 RESTRICT）。 */
    public FkAction onUpdate() {
        return onUpdate;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("FOREIGN KEY (")
                .append(String.join(", ", childColumns)).append(") REFERENCES ")
                .append(refTable).append('(').append(String.join(", ", refColumns)).append(')');
        if (onDelete != FkAction.RESTRICT) {
            sb.append(" ON DELETE ").append(onDelete);
        }
        if (onUpdate != FkAction.RESTRICT) {
            sb.append(" ON UPDATE ").append(onUpdate);
        }
        return sb.toString();
    }
}
