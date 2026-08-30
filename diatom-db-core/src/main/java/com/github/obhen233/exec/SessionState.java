package com.github.obhen233.exec;

import com.github.obhen233.auth.system.User;
import com.github.obhen233.sql.dialect.Dialect;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 连接级会话状态（P23/P13/P21）：{@code LAST_INSERT_ID}、本会话各序列的最近值（CURRVAL）、
 * 认证主用户（{@link #user()}，null = 匿名）与 SQL 方言（{@link #dialect()}，P21）。
 * <p>
 * 每个连接一个实例（默认 Executor 自带一个，网络层 {@code Session} 每连接建一个并
 * 经 {@code Executor.runInSession} 临时绑定），保证多连接互不串扰。
 */
public final class SessionState {

    private long lastInsertId;
    private final Map<String, Long> currvals = new HashMap<>();
    private volatile User user; // P13 认证主用户；null = 匿名
    private volatile Dialect dialect = Dialect.DIATOM; // P21 会话方言；默认 DiatomDB 原生
    private volatile String currentDatabase; // P28 当前库；null/空 = 默认根库（裸表名）
    private volatile String host = "localhost"; // P28 连接主机（网络层取对端地址；本地默认 localhost）

    public synchronized long lastInsertId() {
        return lastInsertId;
    }

    public synchronized void setLastInsertId(long v) {
        this.lastInsertId = v;
    }

    /** 本会话序列最近值；未在本会话分配过返回 null。 */
    public synchronized Long currval(String seq) {
        return currvals.get(normalize(seq));
    }

    public synchronized void setCurrval(String seq, long v) {
        currvals.put(normalize(seq), v);
    }

    /** P13 当前认证用户；null = 匿名（未登录）。 */
    public User user() {
        return user;
    }

    /** P13 登录成功绑定主用户。 */
    public synchronized void login(User user) {
        this.user = user;
    }

    /** P13 登出：清除主用户。 */
    public synchronized void logout() {
        this.user = null;
    }

    /** P21 当前 SQL 方言（连接级；SET DIALECT 修改）。 */
    public Dialect dialect() {
        return dialect;
    }

    /** P21 设置方言（null → 默认 DiatomDB 原生）。 */
    public synchronized void setDialect(Dialect dialect) {
        this.dialect = dialect == null ? Dialect.DIATOM : dialect;
    }

    /** P28 当前库名；null/空 = 默认根库（裸表名解析到根引擎）。 */
    public synchronized String currentDatabase() {
        return currentDatabase;
    }

    /** P28 设置当前库（{@code USE db}；null/空 = 回到默认根库）。 */
    public synchronized void setCurrentDatabase(String db) {
        this.currentDatabase = db;
    }

    /** P28 连接主机（对端地址；本地默认 localhost）。 */
    public String host() {
        return host;
    }

    /** P28 设置连接主机（网络层 {@code channelActive} 时绑定）。 */
    public synchronized void setHost(String host) {
        this.host = host == null || host.isEmpty() ? "localhost" : host;
    }

    private static String normalize(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }
}
