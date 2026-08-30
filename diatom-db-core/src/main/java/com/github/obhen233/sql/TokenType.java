package com.github.obhen233.sql;

import java.util.HashMap;
import java.util.Map;

/**
 * 词法单元类型：关键字、字面量、标点/运算符。
 * <p>
 * 关键字通过 {@link #keyword(String)} 由大写词法查表识别（保留字）；标识符如需使用
 * 保留字作列名/表名，可用反引号 {@code `order`}（Lexer 产出 IDENTIFIER）。
 * <p>
 * 枚举顺序约束：**关键字段（SELECT..VARBINARY）必须连续排在字面量/标点之前**，
 * {@link #isKeywordSegment} 依此判定关键字。
 */
public enum TokenType {

    // ==================== 关键字（段 0..VARBINARY） ====================

    /** SELECT 语句。 */
    SELECT, FROM, WHERE, AND, OR, NOT,
    /** 数据操作。 */
    INSERT, INTO, VALUES, UPDATE, SET, DELETE,
    /** DDL。 */
    CREATE, TABLE, PRIMARY, KEY, DISTINCT, AS,
    /** SELECT 修饰。 */
    ORDER, BY, ASC, DESC,
    /** #38 F1 GROUP BY / HAVING（必须在 VARBINARY 前的连续关键字段段）。 */
    GROUP, HAVING,
    /** 分页（PAGE 0 起始，SIZE 页大小；PAGE 必须搭配 SIZE）。 */
    PAGE, SIZE,
    /** JOIN（P8 起：多表连接；逗号连接不占关键字）。 */
    JOIN, INNER, ON,
    /** 事务控制（P9 起：BEGIN/COMMIT/ROLLBACK）。 */
    BEGIN, COMMIT, ROLLBACK,
    /** P17 查询优化：EXPLAIN SELECT ...（打印物理计划）。 */
    EXPLAIN,
    /** P14 字符集与排序规则：CREATE TABLE 列级/表级 CHARACTER SET/CHARSET/COLLATE、
     *  LIKE/NOT LIKE 通配匹配、CONVERT(... USING ...)/CAST(... AS ...)。 */
    CHARACTER, CHARSET, COLLATE, DEFAULT, LIKE, CAST, CONVERT, USING,
    /** P22 完整 DDL：DROP/ALTER/TRUNCATE/RENAME/INDEX/ADD/COLUMN/MODIFY/TO。 */
    DROP, ALTER, TRUNCATE, RENAME, INDEX, ADD, COLUMN, MODIFY, TO,
    /** P23 序列与自增：CREATE/DROP SEQUENCE、NEXT VALUE FOR。 */
    SEQUENCE, NEXT, VALUE, FOR,
    /** P26 完整约束：UNIQUE、FOREIGN KEY + REFERENCES、ON DELETE/UPDATE 级联动作。 */
    UNIQUE, FOREIGN, REFERENCES, CASCADE, RESTRICT,
    /** P26 分区表：PARTITION BY RANGE|LIST|HASH|KEY (col) PARTITIONS n。 */
    PARTITION, RANGE, LIST, HASH,
    /** P26 事件调度：CREATE EVENT ... ON SCHEDULE EVERY n [SECOND|MINUTE|HOUR|DAY|WEEK] DO stmt。 */
    EVENT, SCHEDULE, EVERY, SECOND, MINUTE, HOUR, DAY, WEEK, DO,
    /** P26 ALTER EVENT ENABLE/DISABLE。 */
    ENABLE, DISABLE,
    /** P20 备份恢复：BACKUP/RESTORE DATABASE、FLASHBACK TABLE、PURGE BINLOG。 */
    BACKUP, DATABASE, INCREMENTAL, RESTORE, FLASHBACK, BEFORE, TIME, LSN, PURGE, BINLOG,
    /** P13 认证/授权：LOGIN/LOGOUT、GRANT/REVOKE（USER/ROLE/POLICY/MASK/PASSWORD 用标识符匹配）。 */
    LOGIN, LOGOUT, GRANT, REVOKE,
    /** P31 SQL99 窗口函数与递归查询：OVER(PARTITION BY/ORDER BY/帧)、WITH [RECURSIVE] CTE、UNION [ALL]、帧 BETWEEN。 */
    OVER, WITH, RECURSIVE, WINDOW, UNION, ALL, BETWEEN,
    /** P31 窗口帧边界：ROWS/RANGE ... UNBOUNDED/n PRECEDING/CURRENT ROW/n FOLLOWING。 */
    ROWS, UNBOUNDED, PRECEDING, FOLLOWING, CURRENT,
    /** P21 方言/存储对象：SET DIALECT、方言分页 LIMIT/OFFSET、CREATE [OR REPLACE] [MATERIALIZED] VIEW、
     *  CREATE [FUNCTION|PROCEDURE|TRIGGER]、过程块语句（DECLARE/END/IF/THEN/ELSEIF/ELSE/WHILE/CALL/SIGNAL/RETURN）。 */
    DIALECT, LIMIT, OFFSET,
    VIEW, REPLACE, MATERIALIZED, REFRESH,
    PROCEDURE, FUNCTION, TRIGGER, CALL, AFTER,
    DECLARE, END, IF, THEN, ELSEIF, ELSE, WHILE, SIGNAL, SQLSTATE, RETURNS, RETURN,
    /** P28 多库 + 信息模式：USE / SHOW / SCHEMA（DATABASE 别名）/ CURRENT_USER。 */
    USE, SHOW, SCHEMA, CURRENT_USER,
    /** F2 子查询/条件表达式：IN、EXISTS、IS [NOT] NULL/TRUE/FALSE、CASE WHEN THEN（ELSE/END 已存在）。 */
    IN, IS, EXISTS, CASE, WHEN,
    /** 字面量关键字。 */
    TRUE, FALSE, NULL,
    /** 列类型（CREATE TABLE）。 */
    INT, BIGINT, FLOAT, DOUBLE, VARCHAR, VARBINARY,

    // ==================== 字面量 ====================

    /** 数值（整数或小数，Lexer 已扫描文本）。 */
    NUMBER,
    /** 字符串（已去除引号与 '' 转义）。 */
    STRING,
    /** 标识符（含反引号引用的保留字）。 */
    IDENTIFIER,

    // ==================== 标点 / 运算符 ====================

    LPAREN, RPAREN, COMMA, SEMICOLON, DOT,
    /** 乘号 / SELECT *。 */
    STAR, EQ, NEQ, LT, GT, LE, GE, PLUS, MINUS, SLASH,
    /** P21 方言运算符：postgres 的 ||（字符串拼接）与 ::（类型强转）。 */
    CONCAT, COLONCOLON,
    /** P28 网络权限：'user'@'host' 的主机分隔符。 */
    AT,

    /** 输入结束。 */
    EOF;

    private static final Map<String, TokenType> KEYWORDS = new HashMap<>();

    static {
        for (TokenType t : values()) {
            if (isKeywordSegment(t)) {
                KEYWORDS.put(t.name(), t);
            }
        }
    }

    /** 是否处于关键字段（SELECT..VARBINARY，含类型关键字）。 */
    private static boolean isKeywordSegment(TokenType t) {
        return t.ordinal() <= VARBINARY.ordinal();
    }

    /**
     * 按词法（大写）查关键字类型；非关键字返回 null。
     *
     * @param upper 已大写的标识符文本
     */
    public static TokenType keyword(String upper) {
        return KEYWORDS.get(upper);
    }

    /** 词法显示名（如 "SELECT"、"="）。 */
    public String display() {
        return name();
    }

    /** 运算符符号（如 "="、"+"），供表达式 toString 渲染；非运算符返回枚举名。 */
    public String symbol() {
        switch (this) {
            case EQ: return "=";
            case NEQ: return "!=";
            case LT: return "<";
            case GT: return ">";
            case LE: return "<=";
            case GE: return ">=";
            case PLUS: return "+";
            case MINUS: return "-";
            case STAR: return "*";
            case SLASH: return "/";
            case AND: return "AND";
            case OR: return "OR";
            default: return name();
        }
    }

    /** 是否比较运算符（表达式解析用）。 */
    public boolean isComparison() {
        return this == EQ || this == NEQ || this == LT || this == GT || this == LE || this == GE;
    }

    /** 是否算术/逻辑二元运算符（加减乘除与 AND/OR）。 */
    public boolean isArithmetic() {
        return this == PLUS || this == MINUS || this == STAR || this == SLASH;
    }

    /** 供调试用。 */
    @Override
    public String toString() {
        return name();
    }
}
