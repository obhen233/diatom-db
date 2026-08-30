package com.github.obhen233.type.errorcode;

/**
 * 错误码枚举（P29）—— diatom-db 自维护错误码体系的唯一事实源。
 * <p>
 * 每项含：数值 {@code code}（自研编号，不复刻 MySQL）、标准 5 字符 {@code sqlstate}
 * （对齐 JDBC {@code SQLException.getSQLState()}）与英文描述模板 {@code description}
 * （{@code {0}} 占位符可由 {@link #format} 填充对象名）。
 * <p>
 * 分类段（按 {@code code/1000}）：
 * <ul>
 *   <li>1xxx 解析类（词法/语法）；</li>
 *   <li>2xxx 执行类（缺表/缺列/类型/函数）；</li>
 *   <li>3xxx 权限/认证类；</li>
 *   <li>4xxx 事务/锁类；</li>
 *   <li>5xxx 存储/IO 类；</li>
 *   <li>6xxx 协议/通信类。</li>
 * </ul>
 * 代码与 {@code information_schema.error_codes} 表同源（{@link ErrorCodeTable} 从本枚举即时生成），
 * 新增错误码只改本枚举，各出口（网络 ERROR 包 / JDBC SQLException / Web API / Shell）自动同步。
 */
public enum ErrorCode {

    // ============ 1xxx 解析类 ============

    /** 语法/词法错误（SQL 无法解析）。 */
    PARSE_ERROR(1001, "42000", "Syntax error"),

    // ============ 2xxx 执行类 ============

    /** 通用执行错误。 */
    EXEC_ERROR(2001, "HY000", "Execution error"),
    /** 表不存在。 */
    TABLE_NOT_FOUND(2002, "42S02", "Table '{0}' doesn't exist"),
    /** 列不存在。 */
    COLUMN_NOT_FOUND(2003, "42S22", "Column '{0}' doesn't exist"),
    /** 类型不匹配 / 类型转换失败。 */
    TYPE_MISMATCH(2004, "42000", "Type mismatch"),
    /** 主键/唯一键冲突。 */
    DUPLICATE_KEY(2005, "23000", "Duplicate key"),
    /** 函数不存在。 */
    FUNCTION_NOT_FOUND(2006, "42000", "Function '{0}' does not exist"),
    /** 库不存在（P28 多库）。 */
    DATABASE_NOT_FOUND(2007, "3D000", "Database '{0}' doesn't exist"),
    /** 库已存在（P28 多库）。 */
    DATABASE_EXISTS(2008, "3D001", "Database '{0}' already exists"),

    // ============ 3xxx 权限/认证类 ============

    /** 权限不足。 */
    PERMISSION_DENIED(3001, "42000", "Permission denied"),
    /** 需要认证（未登录访问受保护对象）。 */
    AUTHENTICATION_REQUIRED(3002, "28000", "Authentication required"),
    /** 用户名或密码错误。 */
    INVALID_USER_OR_PASSWORD(3003, "28000", "Invalid user or password"),

    // ============ 4xxx 事务/锁类 ============

    /** 锁等待超时。 */
    LOCK_TIMEOUT(4001, "40001", "Lock wait timeout exceeded"),
    /** 死锁检测。 */
    DEADLOCK(4002, "40001", "Deadlock detected"),
    /** 提交冲突（first-committer-wins 被拒）。 */
    COMMIT_CONFLICT(4003, "40001", "Commit conflict"),

    // ============ 5xxx 存储/IO 类 ============

    /** 存储/IO 错误。 */
    STORAGE_ERROR(5001, "HY000", "Storage error"),
    /** 内部错误（未分类运行时异常）。 */
    INTERNAL_ERROR(5002, "HY000", "Internal error"),

    // ============ 6xxx 协议/通信类 ============

    /** 协议错误（帧/编码不合法）。 */
    PROTOCOL_ERROR(6001, "08S01", "Protocol error"),
    /** 通信失败（连接断开等）。 */
    COMMUNICATION_ERROR(6002, "08S01", "Communication error");

    private final int code;
    private final String sqlstate;
    private final String description;

    ErrorCode(int code, String sqlstate, String description) {
        this.code = code;
        this.sqlstate = sqlstate;
        this.description = description;
    }

    /** 数值错误码（唯一）。 */
    public int code() {
        return code;
    }

    /** 标准 5 字符 SQLSTATE。 */
    public String sqlstate() {
        return sqlstate;
    }

    /** 英文描述模板（可含 {@code {0}} 占位符）。 */
    public String description() {
        return description;
    }

    /** 分类名（"PARSE" / "EXEC" / "AUTH" / "TXN" / "STORAGE" / "PROTOCOL"）。 */
    public String category() {
        return categoryOf(code);
    }

    /** 用对象名填充描述模板；无占位符时原样返回。 */
    public String format(Object... args) {
        String s = description;
        for (int i = 0; i < args.length; i++) {
            s = s.replace("{" + i + "}", String.valueOf(args[i]));
        }
        return s;
    }

    /** 由数值码推分类名。 */
    public static String categoryOf(int code) {
        switch (code / 1000) {
            case 1:
                return "PARSE";
            case 2:
                return "EXEC";
            case 3:
                return "AUTH";
            case 4:
                return "TXN";
            case 5:
                return "STORAGE";
            case 6:
                return "PROTOCOL";
            default:
                return "UNKNOWN";
        }
    }
}
