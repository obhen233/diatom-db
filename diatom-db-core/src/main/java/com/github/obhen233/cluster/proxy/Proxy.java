package com.github.obhen233.cluster.proxy;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * SQL 读写分类与路由决策（P19 集群 读写分离）。
 * <p>
 * 分类基于语句首关键字（先剥离前导注释与空白）：写语句（DML/DDL/事务控制）→ Leader，
 * 读语句（SELECT/SHOW/DESCRIBE/EXPLAIN 等）→ 按 {@link RoutePolicy} 路由。
 * 与 db.md §28.5 的 {@code isWriteRequest} 对齐，扩展了 REPLACE/RENAME/GRANT/REVOKE。
 */
public final class Proxy {

    /** 语句类别。 */
    public enum RequestKind { READ, WRITE, BEGIN, COMMIT, ROLLBACK }

    private static final Set<String> WRITE_STARTS = new HashSet<>(Arrays.asList(
            "INSERT", "UPDATE", "DELETE", "CREATE", "ALTER", "DROP", "TRUNCATE",
            "REPLACE", "RENAME", "GRANT", "REVOKE", "LOAD", "BACKUP", "RESTORE",
            "CALL", "LOCK", "UNLOCK", "ANALYZE", "OPTIMIZE", "FLUSH", "SET", "USE"));

    private Proxy() {
    }

    /** 分类一条 SQL（剥离前导注释/空白后按首关键字判定）。 */
    public static RequestKind classify(String sql) {
        String t = leadingKeyword(sql);
        if (t.isEmpty()) {
            return RequestKind.READ;
        }
        if (t.startsWith("BEGIN") || t.startsWith("START TRANSACTION")) {
            return RequestKind.BEGIN;
        }
        if (t.startsWith("COMMIT") || t.startsWith("END")) {
            return RequestKind.COMMIT;
        }
        if (t.startsWith("ROLLBACK") || t.startsWith("ABORT")) {
            return RequestKind.ROLLBACK;
        }
        if (WRITE_STARTS.contains(t)) {
            return RequestKind.WRITE;
        }
        return RequestKind.READ;
    }

    /** 是否写语句（含事务控制）—— 须路由到 Leader。 */
    public static boolean isWrite(String sql) {
        RequestKind k = classify(sql);
        return k != RequestKind.READ;
    }

    /** 是否事务控制语句（BEGIN/COMMIT/ROLLBACK）。 */
    public static boolean isTransactionControl(String sql) {
        RequestKind k = classify(sql);
        return k == RequestKind.BEGIN || k == RequestKind.COMMIT || k == RequestKind.ROLLBACK;
    }

    /** 是否读语句。 */
    public static boolean isRead(String sql) {
        return classify(sql) == RequestKind.READ;
    }

    /** 剥离前导注释与空白后的首个关键字（大写）。 */
    private static String leadingKeyword(String sql) {
        String s = sql == null ? "" : sql;
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == '-' && i + 1 < n && s.charAt(i + 1) == '-') {
                while (i < n && s.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                int end = s.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 2;
                continue;
            }
            break;
        }
        // 收集首个词
        int start = i;
        while (i < n && !Character.isWhitespace(s.charAt(i))
                && s.charAt(i) != '(' && s.charAt(i) != ';') {
            i++;
        }
        return s.substring(start, i).toUpperCase(Locale.ROOT).trim();
    }
}
