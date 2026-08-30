package com.github.obhen233.jdbc.dialect;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;

import org.hibernate.MappingException;
import org.hibernate.dialect.Dialect;
import org.hibernate.dialect.identity.IdentityColumnSupport;
import org.hibernate.dialect.identity.IdentityColumnSupportImpl;
import org.hibernate.dialect.pagination.LimitHandler;
import org.hibernate.engine.spi.RowSelection;

/**
 * P32 Hibernate 方言：让 ORM（Hibernate 5.6）经 JDBC 直连 diatom-db。
 *
 * <p>三条主线（对齐 diatom-db 实际能力）：
 * <ol>
 *   <li><b>类型映射</b>——diatom-db 列类型只有 INT/BIGINT/FLOAT/DOUBLE/VARCHAR/VARBINARY
 *       （P7/P14），把 Hibernate 期望的 JDBC 类型码（Types.*）映射到这些列类型；
 *       VARCHAR/VARBINARY 用 {@code $l} 占位符承接长度。</li>
 *   <li><b>主键生成</b>——自增列（P23 {@code AUTO_INCREMENT}）→
 *       IDENTITY 策略：插后执行 {@code SELECT LAST_INSERT_ID()} 取回生成键
 *       （走 identity select 路径，不用 JDBC getGeneratedKeys——驱动该路径返回空结果集）；
 *       显式序列（P23 {@code NEXT VALUE FOR}）→ {@code SELECT NEXT VALUE FOR <seq>}。</li>
 *   <li><b>分页方言</b>——diatom-db 不用 LIMIT，用定制 {@code PAGE n SIZE m}（P7，n 从 0 起），
 *       经 {@link LimitHandler} 把 Hibernate 的 maxRows/firstRow（行偏移）映射为
 *       {@code PAGE (firstRow/maxRows) SIZE maxRows} 追加到语句尾（diatom 的 PAGE 是页索引，
 *       对齐偏移精确）。</li>
 * </ol>
 *
 * <p>hibernate-core 为 provided 依赖：方言类只依赖 hibernate-core，不引 diatom 内部模块，
 * 保证单 jar（diatom-all.jar）无循环依赖。JDK8 兼容线 Hibernate 5.4/5.6。
 */
public class DiatomDialect extends Dialect {

    public DiatomDialect() {
        super();
        // diatom-db 类型集（P7/P14）：INT/BIGINT/FLOAT/DOUBLE/VARCHAR/VARBINARY
        registerColumnType(Types.BIGINT, "BIGINT");
        registerColumnType(Types.INTEGER, "INT");
        registerColumnType(Types.TINYINT, "INT");
        registerColumnType(Types.SMALLINT, "INT");
        registerColumnType(Types.FLOAT, "FLOAT");
        registerColumnType(Types.REAL, "FLOAT");
        registerColumnType(Types.DOUBLE, "DOUBLE");
        // B9：diatom 无 DECIMAL/NUMERIC，映射 DOUBLE（模板无 $p/$s/$l 占位符，
        // Hibernate TypeNames.replace 对缺失占位符是 no-op → 不带精度/小数位后缀）
        registerColumnType(Types.NUMERIC, "DOUBLE");
        registerColumnType(Types.DECIMAL, "DOUBLE");
        registerColumnType(Types.VARCHAR, "VARCHAR($l)");
        registerColumnType(Types.VARBINARY, "VARBINARY($l)");
        registerColumnType(Types.BINARY, "VARBINARY($l)");
        registerColumnType(Types.LONGVARBINARY, "VARBINARY($l)");
        // B9：diatom 无日期/时间类型，日期字符串存 VARCHAR
        registerColumnType(Types.DATE, "VARCHAR($l)");
        registerColumnType(Types.TIME, "VARCHAR($l)");
        registerColumnType(Types.TIMESTAMP, "VARCHAR($l)");
        // diatom 无 BOOLEAN 列（布尔以 INT 0/1 存储，P11 经 getBoolean 转换）
        registerColumnType(Types.BOOLEAN, "INT");
        registerColumnType(Types.BIT, "INT");
    }

    // ==================== 自增主键（P23 AUTO_INCREMENT） ====================

    @Override
    public IdentityColumnSupport getIdentityColumnSupport() {
        return new IdentityColumnSupportImpl() {
            @Override
            public boolean supportsIdentityColumns() {
                return true;
            }

            @Override
            public boolean supportsInsertSelectIdentity() {
                // diatom 的 LAST_INSERT_ID() 是会话态标量函数，非"插入同一语句返回"，
                // 故不走 insert-select 合并路径，走独立 identity select。
                return false;
            }

            @Override
            public boolean hasDataTypeInIdentityColumn() {
                // 必须 true：Hibernate Table.sqlCreateString 在 true 时输出
                // 「<sqlType> <identityColumnString>」（如 bigint AUTO_INCREMENT），
                // false 时只输出 AUTO_INCREMENT（无类型）→ diatom 解析器报
                // "expected column type ..., got 'AUTO_INCREMENT'"。
                return true;
            }

            @Override
            public String getIdentityColumnString(int type) throws MappingException {
                return "AUTO_INCREMENT";
            }

            @Override
            public String getIdentitySelectString(String table, String column, int type)
                    throws MappingException {
                // P23：LAST_INSERT_ID 为连接级会话态，同一连接插后立即取值。
                // P31 起 SELECT 无 FROM 合法（常量投影）。
                return "SELECT LAST_INSERT_ID()";
            }

            // 不覆写 getIdentityInsertString()——必须保持默认 null：
            // Insert.addIdentityColumn 仅当返回非 null 时才把自增列加入 INSERT
            // 列清单/值清单。返回 "" 会生成 `values (, 'alice')`（解析错误），
            // 返回 null（默认）则自增列被排除，INSERT 只含显式列，插后走
            // identity select 取回生成键。
        };
    }

    // ==================== 序列（P23 NEXT VALUE FOR） ====================

    @Override
    public boolean supportsSequences() {
        return true;
    }

    @Override
    public String getSequenceNextValString(String sequenceName) throws MappingException {
        return "SELECT NEXT VALUE FOR " + sequenceName;
    }

    @Override
    public String getSelectSequenceNextValString(String sequenceName) throws MappingException {
        return "SELECT NEXT VALUE FOR " + sequenceName;
    }

    // ===== 序列 DDL（hbm2ddl 建/删序列）=====
    // 基类 Dialect 的 getCreateSequenceString/getDropSequenceString 直接抛
    // "<cls> does not support sequences"（MappingException），不会先查 supportsSequences()。
    // hbm2ddl=create 的 schema drop/create 阶段会生成这些 DDL，必须覆写产出 diatom 语法
    // （P23：CREATE SEQUENCE s [START WITH n] [INCREMENT BY n] / DROP SEQUENCE s）。

    @Override
    protected String getCreateSequenceString(String sequenceName) throws MappingException {
        return "create sequence " + sequenceName;
    }

    @Override
    protected String getCreateSequenceString(String sequenceName, int initialValue, int incrementSize)
            throws MappingException {
        // diatom 无 pooled/cache 语义，直接把 start/increment 落进 DDL（等价逐值分配）。
        return "create sequence " + sequenceName + " start with " + initialValue
                + " increment by " + incrementSize;
    }

    @Override
    protected String getDropSequenceString(String sequenceName) throws MappingException {
        return "drop sequence " + sequenceName;
    }

    // ==================== 分页（P7 PAGE n SIZE m，n 从 0 起） ====================

    @Override
    public boolean supportsLimit() {
        return true;
    }

    @Override
    public boolean supportsLimitOffset() {
        return true;
    }

    /** 兼容旧路径（LegacyLimitHandler）：offset=行偏移、limit=行数，映射 LIMIT/OFFSET（#22）。 */
    @Override
    public String getLimitString(String query, int offset, int limit) {
        return appendLimitOffset(query, offset, limit);
    }

    /** 主路径：Hibernate 5.x 经 LimitHandler 改写分页 SQL。 */
    @Override
    public LimitHandler getLimitHandler() {
        return new LimitHandler() {
            @Override
            public boolean supportsLimit() {
                return true;
            }

            @Override
            public boolean supportsLimitOffset() {
                return true;
            }

            @Override
            public String processSql(String sql, RowSelection selection) {
                if (sql == null || selection == null || selection.getMaxRows() == null) {
                    return sql;
                }
                int max = selection.getMaxRows();
                if (max <= 0) {
                    return sql;
                }
                int first = selection.getFirstRow() == null ? 0 : selection.getFirstRow();
                // #22 行偏移语义：Hibernate 的 firstRow 是行偏移，直接发 LIMIT max OFFSET first
                // （此前用 PAGE first/max SIZE max 表达页索引，非对齐 first 静默错行——core 已支持 OFFSET）。
                return appendLimitOffset(sql, first, max);
            }

            @Override
            public int bindLimitParametersAtStartOfQuery(RowSelection selection,
                    PreparedStatement statement, int index) {
                return 0; // 纯 SQL 文本改写，不绑参数
            }

            @Override
            public int bindLimitParametersAtEndOfQuery(RowSelection selection,
                    PreparedStatement statement, int index) {
                return 0;
            }

            @Override
            public void setMaxRows(RowSelection selection, PreparedStatement statement)
                    throws SQLException {
                // 分页已进 SQL 文本，不依赖 JDBC setMaxRows
            }
        };
    }

    /** 在语句尾追加 {@code LIMIT max [OFFSET first]}（分页子句位于 ORDER BY 之后）。 */
    private static String appendLimitOffset(String sql, int first, int max) {
        StringBuilder sb = new StringBuilder(sql);
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == ';') {
            sb.setLength(len - 1); // 去尾分号，避免分页子句被置于分号后
        }
        sb.append(" LIMIT ").append(max);
        if (first > 0) {
            sb.append(" OFFSET ").append(first);
        }
        return sb.toString();
    }

    @Override
    public boolean supportsCommentOn() {
        return false; // diatom 无 COMMENT ON
    }
}
