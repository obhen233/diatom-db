package com.github.obhen233.txn;

/**
 * 提交冲突（P9）：first-committer-wins 冲突检测失败——本事务快照之后，他人已提交了对
 * 本事务写过的同一主键的版本（lost update / write-write 冲突）。该事务必须中止。
 */
public class CommitConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public CommitConflictException(String message) {
        super(message);
    }

    public CommitConflictException(String message, Throwable cause) {
        super(message, cause);
    }
}
