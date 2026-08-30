package com.github.obhen233.web;

/**
 * P12 Web SQL 工具：查询请求 DTO（POST /api/query 与 /api/explain 的 JSON 体）。
 * <p>
 * {@code maxRows} 为结果行数上限（默认 1000，防止大结果集撑爆浏览器/内存）；
 * 超限时响应携带 {@code truncated=true} 并截断行数据。
 * <p>
 * P34 {@code database} 为 P28 多库目标库（null/空 = 默认根库）：执行前经会话
 * {@code setCurrentDatabase} 把裸表名限定到该库。
 */
public final class QueryRequest {

    /** 要执行的 SQL（一次一条）。 */
    private String sql;
    /** 结果行数上限，默认 1000。 */
    private int maxRows = 1000;
    /** P28 多库目标库；null/空 = 默认根库。 */
    private String database;

    public String getSql() {
        return sql;
    }

    public void setSql(String sql) {
        this.sql = sql;
    }

    public int getMaxRows() {
        return maxRows;
    }

    public void setMaxRows(int maxRows) {
        this.maxRows = maxRows;
    }

    public String getDatabase() {
        return database;
    }

    public void setDatabase(String database) {
        this.database = database;
    }
}
