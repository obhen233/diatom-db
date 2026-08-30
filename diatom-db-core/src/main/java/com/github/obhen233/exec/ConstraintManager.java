package com.github.obhen233.exec;

import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.type.Schema;
import com.github.obhen233.type.constraint.FkAction;
import com.github.obhen233.type.constraint.ForeignKeyDef;
import com.github.obhen233.type.constraint.UniqueConstraint;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * P26 约束强制（SQL 层，正确性优先）：UNIQUE（含表级 UNIQUE (col...) 与列级 UNIQUE）、
 * FOREIGN KEY（子行引用存在性 + 父行 CASCADE / SET NULL / RESTRICT 级联）。
 * <p>
 * 实现为 Executor 层全表扫描校验（非引擎索引）——不对存储做侵入性改造，5 引擎共用。
 * 无约束表零开销：所有入口首行 {@code !hasConstraints()} 短路。
 * <p>
 * 语义对齐 MySQL：唯一约束/外键列含 NULL 时跳过校验（NULL 不参与）；父行删除/更新触发
 * ON DELETE/ON UPDATE 动作（缺省 RESTRICT）；级联递归有深度上限 {@link #MAX_FK_DEPTH}。
 * 语句级校验为 best-effort（非事务引擎无并发重复检测）；未使用显式索引，大表 INSERT 代价
 * O(n)——MVP 取舍，文档注明。
 */
public final class ConstraintManager {

    /** 级联递归深度上限（防环）。 */
    static final int MAX_FK_DEPTH = 32;

    private final StorageEngine engine;

    public ConstraintManager(StorageEngine engine) {
        this.engine = engine;
    }

    // ==================== 子行写路径（INSERT / UPDATE 新值） ====================

    /** INSERT 前校验：UNIQUE 重复 + 外键父行存在。 */
    public void checkInsert(Schema s, byte[][] vals) {
        if (!s.hasConstraints()) {
            return;
        }
        checkUnique(s, vals, null);
        checkChildFk(s, vals);
    }

    /** UPDATE 前校验：UNIQUE 重复（排除自身）+ 外键父行存在。 */
    public void checkUpdate(Schema s, byte[][] vals, PK oldPk) {
        if (!s.hasConstraints()) {
            return;
        }
        checkUnique(s, vals, oldPk);
        checkChildFk(s, vals);
    }

    /** 逐列检查 UNIQUE 约束；任一列 NULL 则该约束跳过（MySQL 语义：NULL 可重复）。 */
    private void checkUnique(Schema s, byte[][] vals, PK excludePk) {
        if (s.uniques() == null) {
            return;
        }
        for (UniqueConstraint u : s.uniques()) {
            if (!allNonNull(s, u.columns(), vals)) {
                continue;
            }
            if (findRowMatching(s, u.columns(), vals, excludePk) != null) {
                throw new SqlExecException("Duplicate entry for UNIQUE constraint on ("
                        + String.join(", ", u.columns()) + ") in " + s.tableName());
            }
        }
    }

    /** 逐外键检查父行存在；子外键列任一 NULL 跳过（MySQL：NULL 外键不校验）。 */
    private void checkChildFk(Schema s, byte[][] vals) {
        if (s.foreignKeys() == null) {
            return;
        }
        for (ForeignKeyDef fk : s.foreignKeys()) {
            if (!allNonNull(s, fk.childColumns(), vals)) {
                continue;
            }
            if (!parentRowExists(fk, s, vals)) {
                throw new SqlExecException("Cannot add or update a child row: a foreign key constraint fails ("
                        + fk + ") in " + s.tableName());
            }
        }
    }

    // ==================== 父行写路径（DELETE / UPDATE 触发级联） ====================

    /**
     * DELETE 前校验：被删父行的 ON DELETE 动作（RESTRICT 拦截 / CASCADE 删子 / SET NULL）。
     * <p>
     * 注意：不能以父表自身是否有约束短路——外键定义在<b>子表</b>上，父表可能零约束却被
     * 其它表引用。故只以 {@code row == null} 短路（applyParentFk 内部对无外键库零开销）。
     */
    public void checkParentDelete(String table, Schema s, Row row) {
        if (row == null) {
            return;
        }
        applyParentFk(table, s, row, null, 0, false);
    }

    /** UPDATE 前校验：父引用列值变化时触发 ON UPDATE 动作。 */
    public void checkParentUpdate(String table, Schema s, Row oldRow, byte[][] newVals) {
        if (oldRow == null) {
            return;
        }
        applyParentFk(table, s, oldRow, newVals, 0, true);
    }

    /** 找到「以 table 为父表」的所有外键，对匹配子行执行动作。 */
    private void applyParentFk(String parentTable, Schema parentSchema, Row parentRow,
                               byte[][] newParentVals, int depth, boolean isUpdate) {
        if (depth >= MAX_FK_DEPTH) {
            throw new SqlExecException("foreign key cascade exceeds max depth " + MAX_FK_DEPTH);
        }
        for (String childTable : engine.tableNames()) {
            Schema cs = engine.schema(childTable);
            if (cs == null || cs.foreignKeys() == null) {
                continue;
            }
            for (ForeignKeyDef fk : cs.foreignKeys()) {
                if (!fk.refTable().equalsIgnoreCase(parentTable)) {
                    continue;
                }
                if (isUpdate && !parentRefChanged(fk, parentSchema, parentRow, newParentVals)) {
                    continue; // 引用列值未变：不触发 ON UPDATE
                }
                FkAction action = isUpdate ? fk.onUpdate() : fk.onDelete();
                applyToChildren(cs, fk, parentSchema, parentRow, action, depth, isUpdate, newParentVals);
            }
        }
    }

    /** 扫描子表收集匹配父行的子行，随后对每个执行动作；级联/置空后递归触发更深层外键。
     *  先收集再执行（cursor 关闭后），避免在游标迭代期间修改同一张表（磁盘树游标不免疫）。 */
    private void applyToChildren(Schema cs, ForeignKeyDef fk, Schema ps, Row parentRow,
                                 FkAction action, int depth, boolean isUpdate, byte[][] newParentVals) {
        List<Row> children = new ArrayList<>();
        Cursor c = engine.scan(cs.tableName(), null);
        try {
            while (c.next()) {
                Row child = c.row();
                if (childMatchesParent(ps, fk.refColumns(), parentRow, cs, fk.childColumns(), child)) {
                    children.add(child);
                }
            }
        } finally {
            c.close();
        }
        for (Row child : children) {
            switch (action) {
                case RESTRICT:
                    throw new SqlExecException("Cannot delete or update a parent row: a foreign key constraint fails ("
                            + fk + ")");
                case CASCADE: {
                    byte[][] nv = rowBytes(cs, child);
                    if (isUpdate) {
                        for (int i = 0; i < fk.childColumns().size(); i++) {
                            nv[cs.indexOf(fk.childColumns().get(i))] =
                                    newParentVals[ps.indexOf(fk.refColumns().get(i))];
                        }
                        Row updated = new Row(new PK(nv[cs.primaryKeyIndex()]), nv);
                        updateQuietly(cs.tableName(), child.pk(), updated);
                        applyParentFk(cs.tableName(), cs, updated, nv, depth + 1, true);
                    } else {
                        deleteQuietly(cs.tableName(), child.pk());
                        applyParentFk(cs.tableName(), cs, child, null, depth + 1, false);
                    }
                    break;
                }
                case SET_NULL: {
                    byte[][] nv = rowBytes(cs, child);
                    for (int i = 0; i < fk.childColumns().size(); i++) {
                        int ci = cs.indexOf(fk.childColumns().get(i));
                        if (!cs.column(ci).nullable()) {
                            throw new SqlExecException("Cannot set null on non-nullable foreign key column '"
                                    + cs.column(ci).name() + "' in " + cs.tableName());
                        }
                        nv[ci] = null;
                    }
                    Row updated = new Row(new PK(nv[cs.primaryKeyIndex()]), nv);
                    updateQuietly(cs.tableName(), child.pk(), updated);
                    applyParentFk(cs.tableName(), cs, updated, nv, depth + 1, true);
                    break;
                }
                default:
                    throw new IllegalStateException("unknown fk action: " + action);
            }
        }
    }

    // ==================== 查询/匹配工具 ====================

    /** 扫描表找匹配行（唯一约束用）；excludePk 非 null 时跳过该行（UPDATE 排除自身）。 */
    private Row findRowMatching(Schema s, List<String> cols, byte[][] vals, PK excludePk) {
        Cursor c = engine.scan(s.tableName(), null);
        try {
            while (c.next()) {
                Row r = c.row();
                if (excludePk != null && r.pk() != null && r.pk().equals(excludePk)) {
                    continue;
                }
                if (matches(s, cols, r, vals)) {
                    return r;
                }
            }
        } finally {
            c.close();
        }
        return null;
    }

    /** 父行引用键是否存在：单列主键快速路径（engine.get），否则扫父表。 */
    private boolean parentRowExists(ForeignKeyDef fk, Schema cs, byte[][] vals) {
        Schema ps = requireTableSchema(fk.refTable());
        if (ps.primaryKeyIndex() >= 0 && fk.refColumns().size() == 1
                && ps.column(ps.primaryKeyIndex()).name().equalsIgnoreCase(fk.refColumns().get(0))) {
            int childIdx = cs.indexOf(fk.childColumns().get(0));
            Schema.Column cc = cs.column(childIdx);
            Schema.Column pc = ps.column(ps.primaryKeyIndex());
            byte[] pkBytes = Values.encode(pc.type(), Values.decode(cc.type(), vals[childIdx], cc.charset()), pc.charset());
            return engine.get(fk.refTable(), new PK(pkBytes)) != null;
        }
        Cursor c = engine.scan(fk.refTable(), null);
        try {
            while (c.next()) {
                Row r = c.row();
                if (parentMatches(ps, fk.refColumns(), r, cs, fk.childColumns(), vals)) {
                    return true;
                }
            }
        } finally {
            c.close();
        }
        return false;
    }

    /** 子行匹配父行：外键列值逐列相等（按父列 collation）。 */
    private boolean childMatchesParent(Schema ps, List<String> refCols, Row parentRow,
                                       Schema cs, List<String> childCols, Row childRow) {
        for (int i = 0; i < refCols.size(); i++) {
            int pi = ps.indexOf(refCols.get(i));
            int ci = cs.indexOf(childCols.get(i));
            if (!colBytesEqual(ps.column(pi), parentRow.get(pi), childRow.get(ci))) {
                return false;
            }
        }
        return true;
    }

    private boolean parentMatches(Schema ps, List<String> refCols, Row parentRow,
                                  Schema cs, List<String> childCols, byte[][] childVals) {
        for (int i = 0; i < refCols.size(); i++) {
            int pi = ps.indexOf(refCols.get(i));
            int ci = cs.indexOf(childCols.get(i));
            if (!colBytesEqual(ps.column(pi), parentRow.get(pi), childVals[ci])) {
                return false;
            }
        }
        return true;
    }

    /** 行字节值与目标值序列逐列匹配（唯一约束校验用）。 */
    private boolean matches(Schema s, List<String> cols, Row row, byte[][] vals) {
        for (String col : cols) {
            int idx = s.indexOf(col);
            if (!colBytesEqual(s.column(idx), row.get(idx), vals[idx])) {
                return false;
            }
        }
        return true;
    }

    /** 列字节值相等：解码后按列 collation 比较（支持 _ci 折叠相等）。 */
    private static boolean colBytesEqual(Schema.Column col, byte[] a, byte[] b) {
        if (a == null && b == null) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        Object va = Values.decode(col.type(), a, col.charset());
        Object vb = Values.decode(col.type(), b, col.charset());
        return Values.keyEquals(va, vb, col.collation());
    }

    /** 约束列是否全部非 NULL（任一 NULL → 约束不适用）。 */
    private static boolean allNonNull(Schema s, List<String> cols, byte[][] vals) {
        for (String col : cols) {
            if (vals[s.indexOf(col)] == null) {
                return false;
            }
        }
        return true;
    }

    /** 父表引用列是否变化（ON UPDATE 触发判定）。 */
    private static boolean parentRefChanged(ForeignKeyDef fk, Schema ps, Row oldRow, byte[][] newVals) {
        for (String refCol : fk.refColumns()) {
            int pi = ps.indexOf(refCol);
            if (!colBytesEqual(ps.column(pi), oldRow.get(pi), newVals[pi])) {
                return true;
            }
        }
        return false;
    }

    /** 行 → 列字节数组副本（级联构造新行用）。 */
    private static byte[][] rowBytes(Schema s, Row row) {
        byte[][] vals = new byte[s.columnCount()][];
        for (int i = 0; i < vals.length; i++) {
            vals[i] = row.get(i);
        }
        return vals;
    }

    // ==================== CREATE / ALTER 校验 ====================

    /**
     * 建表校验：外键子列存在、被引用表/列存在、类型匹配（InnoDB 语义）。
     * 自引用外键（refTable == 本表）在被引用表未创建时成立——用本表 schema 校验引用列。
     */
    public void validateCreateTable(Schema s) {
        if (s.foreignKeys() == null) {
            return;
        }
        for (ForeignKeyDef fk : s.foreignKeys()) {
            Schema ps = fk.refTable().equalsIgnoreCase(s.tableName())
                    ? s : requireTableSchema(fk.refTable());
            for (int i = 0; i < fk.childColumns().size(); i++) {
                int ci = s.indexOf(fk.childColumns().get(i));
                if (ci < 0) {
                    throw new SqlExecException("foreign key column not found in " + s.tableName() + ": "
                            + fk.childColumns().get(i));
                }
                int pi = ps.indexOf(fk.refColumns().get(i));
                if (pi < 0) {
                    throw new SqlExecException("referenced column not found: " + fk.refTable() + "."
                            + fk.refColumns().get(i));
                }
                if (ps.column(pi).type() != s.column(ci).type()) {
                    throw new SqlExecException("foreign key column type mismatch: " + s.tableName() + "."
                            + fk.childColumns().get(i) + " vs " + fk.refTable() + "." + fk.refColumns().get(i));
                }
            }
        }
    }

    /** ALTER ADD UNIQUE 校验：无同列集合重复约束，且现存行无重复值（全扫，DDL 稀有）。 */
    public void validateAddUnique(Schema s, List<String> cols) {
        if (s.uniques() != null) {
            for (UniqueConstraint u : s.uniques()) {
                if (u.columns().equals(cols)) {
                    throw new SqlExecException("duplicate UNIQUE constraint on ("
                            + String.join(", ", cols) + ") in " + s.tableName());
                }
            }
        }
        List<Row> rows = collectAllRows(s.tableName());
        for (int i = 0; i < rows.size(); i++) {
            for (int j = i + 1; j < rows.size(); j++) {
                if (allColumnsEqualNonNull(s, cols, rows.get(i), rows.get(j))) {
                    throw new SqlExecException("Duplicate entry for UNIQUE constraint on ("
                            + String.join(", ", cols) + ") in " + s.tableName());
                }
            }
        }
    }

    private boolean allColumnsEqualNonNull(Schema s, List<String> cols, Row a, Row b) {
        for (String col : cols) {
            int idx = s.indexOf(col);
            byte[] va = a.get(idx);
            byte[] vb = b.get(idx);
            if (va == null || vb == null || !colBytesEqual(s.column(idx), va, vb)) {
                return false;
            }
        }
        return true;
    }

    private List<Row> collectAllRows(String table) {
        List<Row> rows = new ArrayList<>();
        Cursor c = engine.scan(table, null);
        try {
            while (c.next()) {
                rows.add(c.row());
            }
        } finally {
            c.close();
        }
        return rows;
    }

    private Schema requireTableSchema(String table) {
        Schema s = engine.schema(table);
        if (s == null) {
            throw new SqlExecException(com.github.obhen233.type.errorcode.ErrorCode.TABLE_NOT_FOUND,
                    "no such table: " + table);
        }
        return s;
    }

    /** 级联删子（IOException → SqlExecException，接口不声明）。 */
    private void deleteQuietly(String table, PK pk) {
        try {
            engine.delete(table, pk);
        } catch (IOException e) {
            throw new SqlExecException("foreign key cascade delete failed in " + table, e);
        }
    }

    /** 级联改子（IOException → SqlExecException，接口不声明）。 */
    private void updateQuietly(String table, PK pk, Row row) {
        try {
            engine.update(table, pk, row);
        } catch (IOException e) {
            throw new SqlExecException("foreign key cascade update failed in " + table, e);
        }
    }
}
