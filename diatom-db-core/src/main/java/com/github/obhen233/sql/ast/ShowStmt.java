package com.github.obhen233.sql.ast;

/**
 * SHOW 语句（P28）：{@code SHOW DATABASES} / {@code SHOW TABLES [FROM db] [LIKE 'pat']} /
 * {@code SHOW COLUMNS FROM t [FROM db]} / {@code SHOW USERS} / {@code SHOW GRANTS [FOR user]} /
 * {@code SHOW VARIABLES [LIKE 'pat']} / {@code SHOW ENGINES}。
 * <p>
 * 实现为「查询信息模式视图的语法糖」：Executor 把它翻译成等价 SELECT 并复用普通查询管线。
 */
public final class ShowStmt extends Statement {

    /** SHOW 类别。 */
    public enum Kind { DATABASES, TABLES, COLUMNS, USERS, GRANTS, VARIABLES, ENGINES }

    private final Kind kind;
    private final String table;   // COLUMNS FROM t
    private final String database; // TABLES FROM db / COLUMNS FROM t FROM db
    private final String user;    // GRANTS FOR 'user'@'host'
    private final String like;    // 可选 LIKE 'pattern'

    public ShowStmt(Kind kind, String table, String database, String user, String like) {
        if (kind == null) {
            throw new IllegalArgumentException("kind must be non-null");
        }
        this.kind = kind;
        this.table = table;
        this.database = database;
        this.user = user;
        this.like = like;
    }

    public Kind kind() {
        return kind;
    }

    public String table() {
        return table;
    }

    public String database() {
        return database;
    }

    public String user() {
        return user;
    }

    public String like() {
        return like;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("SHOW ");
        switch (kind) {
            case DATABASES:
                sb.append("DATABASES");
                break;
            case TABLES:
                sb.append("TABLES");
                if (database != null) {
                    sb.append(" FROM ").append(database);
                }
                break;
            case COLUMNS:
                sb.append("COLUMNS FROM ").append(table);
                if (database != null) {
                    sb.append(" FROM ").append(database);
                }
                break;
            case USERS:
                sb.append("USERS");
                break;
            case GRANTS:
                sb.append("GRANTS");
                if (user != null) {
                    sb.append(" FOR ").append(user);
                }
                break;
            case VARIABLES:
                sb.append("VARIABLES");
                break;
            default:
                sb.append("ENGINES");
        }
        if (like != null) {
            sb.append(" LIKE '").append(like).append('\'');
        }
        return sb.toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("ShowStmt ").append(toString()).append('\n');
    }
}
