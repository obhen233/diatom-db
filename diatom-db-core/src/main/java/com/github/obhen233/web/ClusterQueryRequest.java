package com.github.obhen233.web;

/**
 * P34 Web 管理控制台：集群远程查询请求 DTO（POST /api/cluster/query）。
 * <p>
 * {@code nodeId} 为注册节点 id；{@code maxRows} 为结果行数上限（默认 1000）。
 */
public final class ClusterQueryRequest {

    /** 注册节点 id。 */
    private String nodeId;
    /** 在目标节点执行的 SQL。 */
    private String sql;
    /** 结果行数上限，默认 1000。 */
    private int maxRows = 1000;

    public String getNodeId() {
        return nodeId;
    }

    public void setNodeId(String nodeId) {
        this.nodeId = nodeId;
    }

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
}
