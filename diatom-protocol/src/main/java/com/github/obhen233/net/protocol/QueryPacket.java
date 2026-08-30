package com.github.obhen233.net.protocol;

/**
 * 客户端请求包（P10 网络层）：一条 SQL 文本。
 * <p>
 * 线上编码（{@link WireCodec#encodeQuery}）：{@code [int sqlLen LE][UTF-8 sql]}。
 */
public final class QueryPacket {

    private final String sql;

    private QueryPacket(String sql) {
        if (sql == null) {
            throw new IllegalArgumentException("sql must be non-null");
        }
        this.sql = sql;
    }

    public static QueryPacket of(String sql) {
        return new QueryPacket(sql);
    }

    /** SQL 文本。 */
    public String sql() {
        return sql;
    }

    @Override
    public String toString() {
        return "QueryPacket(" + sql + ')';
    }
}
