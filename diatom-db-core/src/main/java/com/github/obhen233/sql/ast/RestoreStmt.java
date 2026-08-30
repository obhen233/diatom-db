package com.github.obhen233.sql.ast;

/**
 * 恢复语句（P20）：{@code RESTORE DATABASE FROM 'backupDir' INTO 'targetDir'
 * [TO LSN n | TO TIME 'ts']}。
 * <p>
 * 恢复 = 全量数据树拷回 + 按目标点（LSN 或提交时间，0=最新）过滤重放增量 binlog 段
 * （{@link com.github.obhen233.backup.Restore}）。目标目录须与当前库分开（进程内恢复
 * 不打断正在运行的引擎）。
 */
public final class RestoreStmt extends Statement {

    private final String backupDir;
    private final String targetDir;
    private final long targetLsn;
    private final long targetTs;

    public RestoreStmt(String backupDir, String targetDir, long targetLsn, long targetTs) {
        if (backupDir == null || backupDir.isEmpty()) {
            throw new IllegalArgumentException("backup dir must be non-empty");
        }
        if (targetDir == null || targetDir.isEmpty()) {
            throw new IllegalArgumentException("target dir must be non-empty");
        }
        this.backupDir = backupDir;
        this.targetDir = targetDir;
        this.targetLsn = targetLsn;
        this.targetTs = targetTs;
    }

    public String backupDir() {
        return backupDir;
    }

    public String targetDir() {
        return targetDir;
    }

    /** 目标 LSN（0 = 不限）。 */
    public long targetLsn() {
        return targetLsn;
    }

    /** 目标提交时间（毫秒；0 = 不限）。 */
    public long targetTs() {
        return targetTs;
    }

    /** 是否 PITR（指定了 LSN 或时间截止）。 */
    public boolean pitr() {
        return targetLsn > 0 || targetTs > 0;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("RESTORE DATABASE FROM '").append(backupDir)
                .append("' INTO '").append(targetDir).append("'");
        if (targetLsn > 0) {
            sb.append(" TO LSN ").append(targetLsn);
        }
        if (targetTs > 0) {
            sb.append(" TO TIME '").append(new java.util.Date(targetTs)).append('\'');
        }
        return sb.toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("RestoreStmt[backupDir=").append(backupDir).append(", targetDir=").append(targetDir)
                .append(", targetLsn=").append(targetLsn).append(", targetTs=").append(targetTs).append("]\n");
    }
}
