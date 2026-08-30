package com.github.obhen233.sql.ast;

/**
 * 闪回语句（P20）：{@code FLASHBACK TABLE t TO BEFORE LSN n | TO BEFORE TIME 'ts'}。
 * <p>
 * 撤销该表从边界点（含）起的 DML，恢复到边界点之前
 * （{@link com.github.obhen233.backup.Flashback}）。边界点起含该表 DDL 时无法闪回。
 */
public final class FlashbackStmt extends Statement {

    private final String table;
    private final long fromLsn;
    private final long fromTs;

    public FlashbackStmt(String table, long fromLsn, long fromTs) {
        if (table == null || table.isEmpty()) {
            throw new IllegalArgumentException("table must be non-empty");
        }
        this.table = table;
        this.fromLsn = fromLsn;
        this.fromTs = fromTs;
    }

    /** 目标表（规范化小写）。 */
    public String table() {
        return table;
    }

    /** 边界 LSN（含；0 = 不限）——首个待撤销记录。 */
    public long fromLsn() {
        return fromLsn;
    }

    /** 边界提交时间（毫秒，含；0 = 不限）。 */
    public long fromTs() {
        return fromTs;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("FLASHBACK TABLE ").append(table).append(" TO BEFORE");
        if (fromLsn > 0) {
            sb.append(" LSN ").append(fromLsn);
        }
        if (fromTs > 0) {
            sb.append(" TIME '").append(new java.util.Date(fromTs)).append('\'');
        }
        return sb.toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("FlashbackStmt[table=").append(table)
                .append(", fromLsn=").append(fromLsn).append(", fromTs=").append(fromTs).append("]\n");
    }
}
