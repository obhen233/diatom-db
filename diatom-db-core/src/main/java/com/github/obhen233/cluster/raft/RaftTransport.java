package com.github.obhen233.cluster.raft;

import java.io.IOException;

/**
 * Raft 节点间传输抽象（P19 集群）：{@code start} 绑定监听端口处理入站 RPC，
 * {@code send} 向指定地址（{@code host:port}）发起同步请求-响应。
 */
public interface RaftTransport extends AutoCloseable {

    /** 入站消息处理器：返回响应（可为 null 表示无需响应）。 */
    interface RaftMessageHandler {
        RaftMessage handle(RaftMessage message);
    }

    /** 绑定监听端口（port=0 取临时端口）并开始接收入站 RPC。 */
    void start(int port, RaftMessageHandler handler) throws IOException;

    /** 向 {@code address}（host:port）发送请求并同步等待响应。 */
    RaftMessage send(String address, RaftMessage message) throws IOException;

    /** 实际监听端口（port=0 时取临时端口）。 */
    int port();

    /** 关闭监听与全部连接。 */
    @Override
    void close();
}
