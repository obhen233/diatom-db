package com.github.obhen233.cluster.raft;

/**
 * Raft 层异常（P19 集群）：非 Leader 写、提交超时、快照安装失败等。
 */
public class RaftException extends RuntimeException {

    public RaftException(String message) {
        super(message);
    }

    public RaftException(String message, Throwable cause) {
        super(message, cause);
    }
}
