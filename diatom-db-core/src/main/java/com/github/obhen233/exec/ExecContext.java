package com.github.obhen233.exec;

import com.github.obhen233.exec.sequence.SequenceManager;

/**
 * 单条语句执行上下文（P23）：绑定序列注册表 + 会话状态，供表达式求值器内的
 * {@code NEXT VALUE FOR / NEXTVAL() / CURRVAL() / LAST_INSERT_ID()} 访问。
 * <p>
 * {@link Executor#execute} 每条语句执行前绑定（执行后还原），线程内生效；
 * 网络层经 {@code Executor.runInSession} 把会话状态换成连接级实例。
 */
final class ExecContext {

    private static final ThreadLocal<ExecContext> CTX = new ThreadLocal<>();

    private final SequenceManager sequences;
    private final SessionState session;

    ExecContext(SequenceManager sequences, SessionState session) {
        this.sequences = sequences;
        this.session = session;
    }

    /** 当前线程上下文；未绑定（不应发生）返回 null。 */
    static ExecContext current() {
        return CTX.get();
    }

    /** 绑定上下文，返回先前值（供 finally 还原）。 */
    static ExecContext bind(ExecContext ctx) {
        ExecContext prev = CTX.get();
        CTX.set(ctx);
        return prev;
    }

    SequenceManager sequences() {
        return sequences;
    }

    /** 当前会话状态（P13 认证主用户经此读取）。 */
    SessionState session() {
        return session;
    }

    /** NEXT VALUE FOR：分配并记录本会话最近值。 */
    long nextValue(String seq) {
        long v = sequences.nextValue(seq);
        session.setCurrval(seq, v);
        return v;
    }

    /** CURRVAL：本会话最近值；未分配过抛错。 */
    long currval(String seq) {
        Long v = session.currval(seq);
        if (v == null) {
            throw new SqlExecException("currval of sequence '" + seq + "' is not yet defined in this session");
        }
        return v;
    }

    long lastInsertId() {
        return session.lastInsertId();
    }

    void setLastInsertId(long v) {
        session.setLastInsertId(v);
    }
}
