package com.github.obhen233.web;

/**
 * P34 Web 管理控制台：集群节点 DTO（注册表条目，非 Raft 成员——P19 Raft 另有成员模型）。
 * <p>
 * 节点由（host, port, name）三元组描述；{@code id} 为注册时分配的短标识。
 */
public final class ClusterNode {

    private String id;
    private String name;
    private String host;
    private int port;

    public ClusterNode() {
    }

    public ClusterNode(String id, String name, String host, int port) {
        this.id = id;
        this.name = name;
        this.host = host;
        this.port = port;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    /** 展示地址 host:port。 */
    public String address() {
        return host + ":" + port;
    }
}
