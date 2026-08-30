package com.github.obhen233.sync;

/**
 * 同步目标配置（P30 慢吐）：目标库 JDBC 连接 + 目标端语义 + 批参数 + 可选 fan-in 源标识列。
 * <p>
 * 一个目标 = 一条独立的同步链路（独立水位/独立消费）。多采集终端可经 {@code sourceId}
 * 汇入同一目标库的同一张表：目标表追加 {@code source_id} 列并纳入复合主键，其值为
 * 本目标的 {@code targetId}，天然隔离各终端数据。
 */
public final class SyncTarget {

    /** 目标端模式：OLTP 主库（upsert 去重）/ BI 分析库（append 幂等）。 */
    public enum Mode {
        /** OLTP：INSERT..ON DUPLICATE KEY UPDATE 按主键去重，DELETE 同步删除。 */
        OLTP,
        /** BI：INSERT IGNORE / ON CONFLICT DO NOTHING 幂等追加，DELETE 跳过（append-only）。 */
        BI
    }

    private final String targetUrl;
    private final String user;
    private final String password;
    private final Mode mode;
    private final String dialect;
    private final String targetId;
    private final int batchSize;
    private final long maxBatchBytes;
    private final String sourceId;

    private SyncTarget(Builder b) {
        if (b.targetUrl == null || b.targetUrl.isEmpty()) {
            throw new IllegalArgumentException("targetUrl is required");
        }
        if (b.targetId == null || b.targetId.isEmpty()) {
            throw new IllegalArgumentException("targetId is required");
        }
        this.targetUrl = b.targetUrl;
        this.user = b.user == null ? "" : b.user;
        this.password = b.password == null ? "" : b.password;
        this.mode = b.mode == null ? Mode.OLTP : b.mode;
        this.dialect = b.dialect == null ? "mysql" : b.dialect;
        this.targetId = b.targetId;
        this.batchSize = b.batchSize <= 0 ? 500 : b.batchSize;
        this.maxBatchBytes = b.maxBatchBytes <= 0 ? 1_048_576L : b.maxBatchBytes;
        this.sourceId = b.sourceId;
    }

    /** JDBC URL（如 {@code jdbc:h2:mem:t;MODE=MySQL;DATABASE_TO_UPPER=false}）。 */
    public String targetUrl() {
        return targetUrl;
    }

    public String user() {
        return user;
    }

    public String password() {
        return password;
    }

    public Mode mode() {
        return mode;
    }

    /** 目标方言：{@code mysql} 或 {@code postgres}（DDL/upsert 语法差异）。 */
    public String dialect() {
        return dialect;
    }

    /** 目标唯一标识（水位文件名、fan-in source_id 值）。 */
    public String targetId() {
        return targetId;
    }

    /** 目标批大小（行数；超阈值即提交）。 */
    public int batchSize() {
        return batchSize;
    }

    /** 目标批字节上限（超阈值即提交）。 */
    public long maxBatchBytes() {
        return maxBatchBytes;
    }

    /** fan-in 源标识列名（可选；null = 单源无该列）。 */
    public String sourceId() {
        return sourceId;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 构建器。 */
    public static final class Builder {
        private String targetUrl;
        private String user;
        private String password;
        private Mode mode;
        private String dialect;
        private String targetId;
        private int batchSize;
        private long maxBatchBytes;
        private String sourceId;

        public Builder targetUrl(String v) {
            this.targetUrl = v;
            return this;
        }

        public Builder user(String v) {
            this.user = v;
            return this;
        }

        public Builder password(String v) {
            this.password = v;
            return this;
        }

        public Builder mode(Mode v) {
            this.mode = v;
            return this;
        }

        public Builder dialect(String v) {
            this.dialect = v;
            return this;
        }

        public Builder targetId(String v) {
            this.targetId = v;
            return this;
        }

        public Builder batchSize(int v) {
            this.batchSize = v;
            return this;
        }

        public Builder maxBatchBytes(long v) {
            this.maxBatchBytes = v;
            return this;
        }

        public Builder sourceId(String v) {
            this.sourceId = v;
            return this;
        }

        public SyncTarget build() {
            return new SyncTarget(this);
        }
    }

    @Override
    public String toString() {
        return "SyncTarget{" + targetId + ", " + mode + ", " + dialect
                + (sourceId == null ? "" : ", sourceId=" + sourceId) + '}';
    }
}
