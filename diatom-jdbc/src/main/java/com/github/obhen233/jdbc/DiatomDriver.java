package com.github.obhen233.jdbc;

import java.nio.charset.Charset;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * DiatomDB JDBC 驱动（P11）：{@code jdbc:diatom:...} 双后端。
 * <p>
 * URL 形态：
 * <ul>
 *   <li>{@code jdbc:diatom://host[:port]} — 远程（连接已运行的 DatabaseServer，默认端口
 *       {@value #DEFAULT_PORT}；可选尾缀 {@code /db} 被忽略，库由服务端持有）；</li>
 *   <li>{@code jdbc:diatom:remote://host[:port]} — 同上，显式远程；</li>
 *   <li>{@code jdbc:diatom:/path/to/db} — 嵌入式（进程内引擎，路径即数据目录）；</li>
 *   <li>{@code jdbc:diatom:embedded:/path/to/db} — 同上，显式嵌入式。</li>
 * </ul>
 * Properties：{@code user}/{@code password} 忽略（无鉴权）；{@code engine} 指定嵌入式引擎
 * （默认 {@code row_mvcc}）；{@code character_set}（别名 {@code charset}）指定连接字符集
 * （P14，仅远程生效——服务端按握手切换编解码；默认 UTF-8 不发握手）。驱动同时经
 * {@code META-INF/services/java.sql.Driver} 自动注册。
 * <p>
 * 注意：驱动只用 JDK {@link Charset} 解析字符集名（薄远程 jar 不含引擎包，不能引用
 * {@code CharsetCodec}）；白名单校验在服务端 {@code SqlHandler} 完成，非白名单字符集
 * 握手被拒并报 SQLException。
 */
public final class DiatomDriver implements java.sql.Driver {

    /** URL 前缀。 */
    public static final String PREFIX = "jdbc:diatom:";
    /** 默认端口（用户 2026-08-17 指定）。 */
    public static final int DEFAULT_PORT = 9609;

    static {
        try {
            DriverManager.registerDriver(new DiatomDriver());
        } catch (SQLException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @Override
    public Connection connect(String url, Properties info) throws SQLException {
        if (!acceptsURL(url)) {
            return null;
        }
        Charset cs = charsetOf(info);
        int readTimeoutMillis = socketTimeoutOf(info);
        String userName = info == null ? null : info.getProperty("user");
        String password = info == null ? null : info.getProperty("password");
        String rest = url.substring(PREFIX.length());
        if (rest.startsWith("remote://")) {
            String authority = stripPath(rest.substring("remote://".length()));
            return new DiatomConnection(url,
                    new RemoteBackend(hostOf(authority), portOf(authority), cs, readTimeoutMillis),
                    cs, userName, password);
        }
        if (rest.startsWith("//")) {
            String authority = stripPath(rest.substring(2));
            return new DiatomConnection(url,
                    new RemoteBackend(hostOf(authority), portOf(authority), cs, readTimeoutMillis),
                    cs, userName, password);
        }
        if (rest.startsWith("embedded:")) {
            rest = rest.substring("embedded:".length());
        }
        return new DiatomConnection(url,
                new EmbeddedBackend(rest, engineOf(info)), cs, userName, password);
    }

    @Override
    public boolean acceptsURL(String url) {
        return url != null && url.startsWith(PREFIX);
    }

    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
        DriverPropertyInfo engine = new DriverPropertyInfo("engine", "row_mvcc");
        engine.description = "embedded engine name (row_mvcc|row_mem|row_disk)";
        DriverPropertyInfo charset = new DriverPropertyInfo("character_set", "UTF-8");
        charset.description = "connection charset for remote links (aliases: charset; default UTF-8)";
        DriverPropertyInfo user = new DriverPropertyInfo("user", null);
        user.description = "P13 credentials: first statement auto-issues LOGIN (empty = anonymous)";
        DriverPropertyInfo password = new DriverPropertyInfo("password", null);
        password.description = "P13 credentials: first statement auto-issues LOGIN (empty = anonymous)";
        DriverPropertyInfo soTimeout = new DriverPropertyInfo("socketTimeout", "0");
        soTimeout.description = "socket read timeout in milliseconds for remote links (0 = no timeout)";
        return new DriverPropertyInfo[]{engine, charset, user, password, soTimeout};
    }

    @Override
    public int getMajorVersion() {
        return 0;
    }

    @Override
    public int getMinorVersion() {
        return 1;
    }

    @Override
    public boolean jdbcCompliant() {
        return false;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException("no parent logger");
    }

    // ==================== URL 解析 ====================

    /** 去掉 authority 之后的 {@code /path}（远程库名，服务端持有，忽略）。 */
    private static String stripPath(String authority) {
        int slash = authority.indexOf('/');
        return slash >= 0 ? authority.substring(0, slash) : authority;
    }

    /** #26/#27：IPv6 方括号字面量 host（{@code [::1]} / {@code [fe80::1]:9609}）取括号内；
     *  无括号按最后一个冒号切（IPv4/hostname）。 */
    private static String hostOf(String authority) {
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            return close > 1 ? authority.substring(1, close) : authority;
        }
        int colon = authority.lastIndexOf(':');
        return colon >= 0 ? authority.substring(0, colon) : authority;
    }

    /** #26/#27：IPv6 方括号后端口（{@code [::1]:9609}）；无端口默认 {@link #DEFAULT_PORT}。 */
    private static int portOf(String authority) throws SQLException {
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close >= 0 && close + 1 < authority.length()) {
                if (authority.charAt(close + 1) != ':') {
                    throw new SQLException("invalid authority in URL: " + authority);
                }
                return parseIntPort(authority.substring(close + 2));
            }
            return DEFAULT_PORT; // [::1] 无端口
        }
        int colon = authority.lastIndexOf(':');
        if (colon < 0) {
            return DEFAULT_PORT;
        }
        return parseIntPort(authority.substring(colon + 1));
    }

    private static int parseIntPort(String p) throws SQLException {
        try {
            return Integer.parseInt(p);
        } catch (NumberFormatException e) {
            throw new SQLException("invalid port in URL: " + p);
        }
    }

    private static String engineOf(Properties info) {
        return info == null ? null : info.getProperty("engine");
    }

    /** 解析远程读超时（#20）：{@code socketTimeout} 毫秒，缺省/空 = 0（无限）。 */
    private static int socketTimeoutOf(Properties info) throws SQLException {
        String v = info == null ? null : info.getProperty("socketTimeout");
        if (v == null || v.trim().isEmpty()) {
            return 0;
        }
        try {
            int t = Integer.parseInt(v.trim());
            if (t < 0) {
                throw new SQLException("socketTimeout must be >= 0: " + v);
            }
            return t;
        } catch (NumberFormatException e) {
            throw new SQLException("invalid socketTimeout: " + v);
        }
    }

    /**
     * 解析连接字符集（P14）：{@code character_set}（别名 {@code charset}）；未指定返回 null
     * （默认 UTF-8，远程不发握手）。用 JDK {@link Charset#forName} 解析（薄远程 jar 不含
     * 引擎白名单）；非法名称抛 SQLException。
     */
    private static Charset charsetOf(Properties info) throws SQLException {
        String name = info == null ? null : info.getProperty("character_set");
        if (name == null || name.trim().isEmpty()) {
            name = info == null ? null : info.getProperty("charset");
        }
        if (name == null || name.trim().isEmpty()) {
            return null;
        }
        try {
            return Charset.forName(name.trim());
        } catch (Exception e) {
            throw new SQLException("unknown character_set: " + name, "0A000", e);
        }
    }
}
