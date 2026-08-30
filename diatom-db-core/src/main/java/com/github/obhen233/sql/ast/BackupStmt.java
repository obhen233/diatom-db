package com.github.obhen233.sql.ast;

/**
 * 备份语句（P20）：{@code BACKUP DATABASE [INCREMENTAL] TO 'dir'}。
 * <p>
 * 全量备份 = 冻结写路径 + checkpoint + 拷贝数据文件 + 记录 binlog 位点
 * （{@link com.github.obhen233.backup.FullBackup}）；增量备份 = 只拷上次全量/增量之后的
 * binlog 段（{@link com.github.obhen233.backup.IncrementalBackup}）。
 */
public final class BackupStmt extends Statement {

    private final boolean incremental;
    private final String dir;

    public BackupStmt(boolean incremental, String dir) {
        if (dir == null || dir.isEmpty()) {
            throw new IllegalArgumentException("backup dir must be non-empty");
        }
        this.incremental = incremental;
        this.dir = dir;
    }

    /** true = 增量备份；false = 全量备份。 */
    public boolean incremental() {
        return incremental;
    }

    /** 备份目录路径（'dir' 字面量）。 */
    public String dir() {
        return dir;
    }

    @Override
    public String toString() {
        return "BACKUP DATABASE" + (incremental ? " INCREMENTAL" : "") + " TO '" + dir + "'";
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("BackupStmt[").append(incremental ? "incremental" : "full")
                .append(", dir=").append(dir).append("]\n");
    }
}
