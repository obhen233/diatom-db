package com.github.obhen233.jdbc;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.RowIdLifetime;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * DiatomDB 数据库元数据（P11）：表/列/类型信息 + 能力声明。
 * <p>
 * P28 起元数据统一走 information_schema 虚拟表（嵌入式/远程双后端一致）：{@code getTables}
 * /{@code getColumns}/{@code getCatalogs}/{@code getSchemas}/{@code getIndexInfo}/{@code getPrimaryKeys}
 * 对 {@code information_schema.tables/columns/databases/indexes} 发 SQL 查询并把结果映射为
 * JDBC 标准元数据 ResultSet——库清单（{@code TABLE_CAT}/{@code TABLE_SCHEM}）如实反映多库。
 * 返回的元数据 ResultSet 均为内存快照（{@link DiatomResultSet}）。
 */
public final class DiatomDatabaseMetaData implements DatabaseMetaData {

    private static final String PRODUCT_NAME = "DiatomDB";
    private static final String PRODUCT_VERSION = "0.0.1";
    private static final String DRIVER_NAME = "diatom-jdbc";
    private static final String DRIVER_VERSION = "0.0.1";

    private final DiatomConnection connection;

    DiatomDatabaseMetaData(DiatomConnection connection) {
        this.connection = connection;
    }

    // ==================== 产品信息 ====================

    @Override
    public String getDatabaseProductName() {
        return PRODUCT_NAME;
    }

    @Override
    public String getDatabaseProductVersion() {
        return PRODUCT_VERSION;
    }

    @Override
    public String getDriverName() {
        return DRIVER_NAME;
    }

    @Override
    public String getDriverVersion() {
        return DRIVER_VERSION;
    }

    @Override
    public int getDriverMajorVersion() {
        return 0;
    }

    @Override
    public int getDriverMinorVersion() {
        return 1;
    }

    @Override
    public int getDatabaseMajorVersion() {
        return 0;
    }

    @Override
    public int getDatabaseMinorVersion() {
        return 0;
    }

    @Override
    public int getJDBCMajorVersion() {
        return 4;
    }

    @Override
    public int getJDBCMinorVersion() {
        return 2;
    }

    @Override
    public String getURL() {
        return connection.url();
    }

    @Override
    public String getUserName() {
        return connection.userName(); // P13 认证用户；匿名返回空串
    }

    @Override
    public Connection getConnection() {
        return connection;
    }

    @Override
    public boolean isReadOnly() {
        return false;
    }

    @Override
    public int getSQLStateType() {
        return DatabaseMetaData.sqlStateSQL99;
    }

    @Override
    public int getResultSetHoldability() {
        return ResultSet.HOLD_CURSORS_OVER_COMMIT;
    }

    @Override
    public int getDefaultTransactionIsolation() throws SQLException {
        return connection.getTransactionIsolation();
    }

    @Override
    public RowIdLifetime getRowIdLifetime() {
        return RowIdLifetime.ROWID_UNSUPPORTED;
    }

    @Override
    public boolean generatedKeyAlwaysReturned() {
        return false;
    }

    // ==================== 表/列/类型元数据 ====================

    @Override
    public ResultSet getTables(String catalog, String schemaPattern, String tableNamePattern,
                               String[] types) throws SQLException {
        List<Object[]> rows = new ArrayList<>();
        boolean wantTable = types == null || types.length == 0 || containsIgnoreCase(types, "TABLE");
        if (wantTable) {
            JdbcResult r = connection.executeMeta(
                    "SELECT table_schema, table_name, table_type FROM information_schema.tables");
            for (Object[] row : r.rows) {
                String db = str(row[0]);
                String table = str(row[1]);
                String tableType = str(row[2]);
                if (!catalogMatches(db, catalog)) {
                    continue;
                }
                if (schemaPattern != null && !schemaPattern.isEmpty() && !like(db, schemaPattern)) {
                    continue;
                }
                if (!like(table, tableNamePattern)) {
                    continue;
                }
                String jdbcType = "BASE TABLE".equalsIgnoreCase(tableType) ? "TABLE" : tableType;
                rows.add(new Object[]{db, null, table, jdbcType,
                        null, null, null, null, null, null});
            }
        }
        return rs(TABLES_COLS, TABLES_TYPES, rows);
    }

    private static final String[] TABLES_COLS = {
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "TABLE_TYPE", "REMARKS",
            "TYPE_CAT", "TYPE_SCHEM", "TYPE_NAME", "SELF_REFERENCING_COL_NAME", "REF_GENERATION"};
    private static final String[] TABLES_TYPES = {
            "VARCHAR", "VARCHAR", "VARCHAR", "VARCHAR", "VARCHAR",
            "VARCHAR", "VARCHAR", "VARCHAR", "VARCHAR", "VARCHAR"};

    @Override
    public ResultSet getColumns(String catalog, String schemaPattern, String tableNamePattern,
                                String columnNamePattern) throws SQLException {
        List<Object[]> rows = new ArrayList<>();
        JdbcResult r = connection.executeMeta(
                "SELECT table_schema, table_name, column_name, data_type, nullable, "
                        + "character_maximum_length FROM information_schema.columns");
        String prevKey = null;
        int ordinal = 0;
        for (Object[] row : r.rows) {
            String db = str(row[0]);
            String table = str(row[1]);
            String colName = str(row[2]);
            String typeName = str(row[3]);
            String nullable = str(row[4]);
            Object lenObj = row.length > 5 ? row[5] : null;
            if (!catalogMatches(db, catalog)) {
                continue;
            }
            if (schemaPattern != null && !schemaPattern.isEmpty() && !like(db, schemaPattern)) {
                continue;
            }
            if (!like(table, tableNamePattern)) {
                continue;
            }
            // 序位 = 表内原始列序（同表行连续递增）
            String key = db + "\u0000" + table;
            if (!key.equals(prevKey)) {
                prevKey = key;
                ordinal = 0;
            }
            ordinal++;
            if (!like(colName, columnNamePattern)) {
                continue;
            }
            int dataType = JdbcTypes.toSqlType(typeName);
            // B10：优先用声明的 VARCHAR(n) 长度；未声明/定长类型回退默认显示宽度
            int size = lenObj instanceof Number
                    ? ((Number) lenObj).intValue() : JdbcTypes.displaySize(typeName);
            boolean isNullable = "YES".equalsIgnoreCase(nullable);
            rows.add(new Object[]{
                    db, null, table, colName,
                    dataType, typeName, size, null, 0, 10,
                    isNullable ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls,
                    null, null, null, null, size, ordinal,
                    isNullable ? "YES" : "NO",
                    null, null, null, null, "NO", "NO"});
        }
        return rs(COLUMNS_COLS, COLUMNS_TYPES, rows);
    }

    private static final String[] COLUMNS_COLS = {
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME",
            "DATA_TYPE", "TYPE_NAME", "COLUMN_SIZE", "BUFFER_LENGTH",
            "DECIMAL_DIGITS", "NUM_PREC_RADIX", "NULLABLE", "REMARKS",
            "COLUMN_DEF", "SQL_DATA_TYPE", "SQL_DATETIME_SUB", "CHAR_OCTET_LENGTH",
            "ORDINAL_POSITION", "IS_NULLABLE", "SCOPE_CATALOG", "SCOPE_SCHEMA",
            "SCOPE_TABLE", "SOURCE_DATA_TYPE", "IS_AUTOINCREMENT", "IS_GENERATEDCOLUMN"};
    private static final String[] COLUMNS_TYPES = {
            "VARCHAR", "VARCHAR", "VARCHAR", "VARCHAR",
            "INT", "VARCHAR", "INT", "INT",
            "INT", "INT", "INT", "VARCHAR",
            "VARCHAR", "INT", "INT", "INT",
            "INT", "VARCHAR", "VARCHAR", "VARCHAR",
            "VARCHAR", "SMALLINT", "VARCHAR", "VARCHAR"};

    @Override
    public ResultSet getPrimaryKeys(String catalog, String schema, String table) throws SQLException {
        List<Object[]> rows = new ArrayList<>();
        JdbcResult r = connection.executeMeta(
                "SELECT table_schema, table_name, column_name, index_name "
                        + "FROM information_schema.indexes WHERE index_name = 'PRIMARY'");
        // #51：KEY_SEQ 按表重置——进入新表行组时归 1（table 参数为 null 全表列举时跨表连续递增是错的）
        String prevKey = null;
        int seq = 1;
        for (Object[] row : r.rows) {
            String db = str(row[0]);
            String t = str(row[1]);
            String col = str(row[2]);
            if (!catalogMatches(db, catalog)) {
                continue;
            }
            if (schema != null && !schema.isEmpty() && !schema.equalsIgnoreCase(db)) {
                continue;
            }
            if (table != null && !eq(table, t)) {
                continue;
            }
            String key = db + "\u0000" + t;
            if (!key.equals(prevKey)) {
                prevKey = key;
                seq = 1;
            }
            rows.add(new Object[]{db, null, t, col, seq, "PRIMARY"});
            seq++;
        }
        return rs(PRIMARY_KEYS_COLS, PRIMARY_KEYS_TYPES, rows);
    }

    private static final String[] PRIMARY_KEYS_COLS = {
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME", "KEY_SEQ", "PK_NAME"};
    private static final String[] PRIMARY_KEYS_TYPES = {
            "VARCHAR", "VARCHAR", "VARCHAR", "VARCHAR", "SMALLINT", "VARCHAR"};

    @Override
    public ResultSet getTypeInfo() throws SQLException {
        List<Object[]> rows = new ArrayList<>();
        rows.add(typeInfo("INT", Types.INTEGER, 10, null, null, true));
        rows.add(typeInfo("BIGINT", Types.BIGINT, 19, null, null, true));
        rows.add(typeInfo("FLOAT", Types.FLOAT, 24, null, null, true));
        rows.add(typeInfo("DOUBLE", Types.DOUBLE, 53, null, null, true));
        rows.add(typeInfo("VARCHAR", Types.VARCHAR, 65535, "'", "'", true));
        rows.add(typeInfo("VARBINARY", Types.VARBINARY, 65535, "0x", "", false));
        rows.add(typeInfo("BOOLEAN", Types.BOOLEAN, 5, "TRUE", "FALSE", false));
        return rs(TYPE_INFO_COLS, TYPE_INFO_TYPES, rows);
    }

    private static Object[] typeInfo(String name, int dataType, int precision,
                                     String prefix, String suffix, boolean caseSensitive) {
        return new Object[]{name, dataType, precision, prefix, suffix, null,
                DatabaseMetaData.typeNullable, caseSensitive,
                DatabaseMetaData.typeSearchable, false, false, false, name,
                0, 0, null, null, 10};
    }

    private static final String[] TYPE_INFO_COLS = {
            "TYPE_NAME", "DATA_TYPE", "PRECISION", "LITERAL_PREFIX", "LITERAL_SUFFIX",
            "CREATE_PARAMS", "NULLABLE", "CASE_SENSITIVE", "SEARCHABLE",
            "UNSIGNED_ATTRIBUTE", "FIXED_PREC_SCALE", "AUTO_INCREMENT", "LOCAL_TYPE_NAME",
            "MINIMUM_SCALE", "MAXIMUM_SCALE", "SQL_DATA_TYPE", "SQL_DATETIME_SUB", "NUM_PREC_RADIX"};
    private static final String[] TYPE_INFO_TYPES = {
            "VARCHAR", "INT", "INT", "VARCHAR", "VARCHAR",
            "VARCHAR", "SMALLINT", "BOOLEAN", "SMALLINT",
            "BOOLEAN", "BOOLEAN", "BOOLEAN", "VARCHAR",
            "SMALLINT", "SMALLINT", "INT", "INT", "INT"};

    @Override
    public ResultSet getTableTypes() throws SQLException {
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[]{"TABLE"});
        return rs(new String[]{"TABLE_TYPE"}, new String[]{"VARCHAR"}, rows);
    }

    @Override
    public ResultSet getCatalogs() throws SQLException {
        List<Object[]> rows = new ArrayList<>();
        JdbcResult r = connection.executeMeta("SELECT schema_name FROM information_schema.databases");
        for (Object[] row : r.rows) {
            rows.add(new Object[]{str(row[0])});
        }
        return rs(new String[]{"TABLE_CAT"}, new String[]{"VARCHAR"}, rows);
    }

    @Override
    public ResultSet getSchemas() throws SQLException {
        return getSchemas(null, null);
    }

    @Override
    public ResultSet getSchemas(String catalog, String schemaPattern) throws SQLException {
        List<Object[]> rows = new ArrayList<>();
        JdbcResult r = connection.executeMeta("SELECT schema_name FROM information_schema.databases");
        for (Object[] row : r.rows) {
            String db = str(row[0]);
            if (!catalogMatches(db, catalog)) {
                continue;
            }
            if (schemaPattern != null && !schemaPattern.isEmpty() && !like(db, schemaPattern)) {
                continue;
            }
            rows.add(new Object[]{db, null});
        }
        return rs(new String[]{"TABLE_SCHEM", "TABLE_CATALOG"},
                new String[]{"VARCHAR", "VARCHAR"}, rows);
    }

    @Override
    public ResultSet getProcedures(String catalog, String schemaPattern, String procedureNamePattern)
            throws SQLException {
        return emptyRs(new String[]{
                "PROCEDURE_CAT", "PROCEDURE_SCHEM", "PROCEDURE_NAME",
                "RESERVED_1", "RESERVED_2", "RESERVED_3",
                "REMARKS", "PROCEDURE_TYPE", "SPECIFIC_NAME"});
    }

    @Override
    public ResultSet getProcedureColumns(String catalog, String schemaPattern, String procedureNamePattern,
                                         String columnNamePattern) throws SQLException {
        return emptyRs(new String[]{
                "PROCEDURE_CAT", "PROCEDURE_SCHEM", "PROCEDURE_NAME", "COLUMN_NAME",
                "COLUMN_TYPE", "DATA_TYPE", "TYPE_NAME", "PRECISION", "LENGTH",
                "SCALE", "RADIX", "NULLABLE", "REMARKS", "COLUMN_DEF",
                "SQL_DATA_TYPE", "SQL_DATETIME_SUB", "CHAR_OCTET_LENGTH",
                "ORDINAL_POSITION", "IS_NULLABLE", "SPECIFIC_NAME"});
    }

    @Override
    public ResultSet getFunctions(String catalog, String schemaPattern, String functionNamePattern)
            throws SQLException {
        return emptyRs(new String[]{
                "FUNCTION_CAT", "FUNCTION_SCHEM", "FUNCTION_NAME",
                "REMARKS", "FUNCTION_TYPE", "SPECIFIC_NAME"});
    }

    @Override
    public ResultSet getFunctionColumns(String catalog, String schemaPattern, String functionNamePattern,
                                        String columnNamePattern) throws SQLException {
        return emptyRs(new String[]{
                "FUNCTION_CAT", "FUNCTION_SCHEM", "FUNCTION_NAME", "COLUMN_NAME",
                "COLUMN_TYPE", "DATA_TYPE", "TYPE_NAME", "PRECISION", "LENGTH",
                "SCALE", "RADIX", "NULLABLE", "REMARKS", "CHAR_OCTET_LENGTH",
                "ORDINAL_POSITION", "IS_NULLABLE", "SPECIFIC_NAME"});
    }

    @Override
    public ResultSet getColumnPrivileges(String catalog, String schema, String table,
                                         String columnNamePattern) throws SQLException {
        return emptyRs(new String[]{
                "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME",
                "GRANTOR", "GRANTEE", "PRIVILEGE", "IS_GRANTABLE"});
    }

    @Override
    public ResultSet getTablePrivileges(String catalog, String schemaPattern, String tableNamePattern)
            throws SQLException {
        return emptyRs(new String[]{
                "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME",
                "GRANTOR", "GRANTEE", "PRIVILEGE", "IS_GRANTABLE"});
    }

    @Override
    public ResultSet getBestRowIdentifier(String catalog, String schema, String table, int scope,
                                          boolean nullable) throws SQLException {
        return emptyRs(new String[]{
                "SCOPE", "COLUMN_NAME", "DATA_TYPE", "TYPE_NAME", "COLUMN_SIZE",
                "BUFFER_LENGTH", "DECIMAL_DIGITS", "PSEUDO_COLUMN"});
    }

    @Override
    public ResultSet getVersionColumns(String catalog, String schema, String table) throws SQLException {
        return emptyRs(new String[]{
                "SCOPE", "COLUMN_NAME", "DATA_TYPE", "TYPE_NAME", "COLUMN_SIZE",
                "BUFFER_LENGTH", "DECIMAL_DIGITS", "PSEUDO_COLUMN"});
    }

    @Override
    public ResultSet getImportedKeys(String catalog, String schema, String table) throws SQLException {
        return emptyRs(KEY_COLS);
    }

    @Override
    public ResultSet getExportedKeys(String catalog, String schema, String table) throws SQLException {
        return emptyRs(KEY_COLS);
    }

    @Override
    public ResultSet getCrossReference(String parentCatalog, String parentSchema, String parentTable,
                                       String foreignCatalog, String foreignSchema, String foreignTable)
            throws SQLException {
        return emptyRs(KEY_COLS);
    }

    private static final String[] KEY_COLS = {
            "PKTABLE_CAT", "PKTABLE_SCHEM", "PKTABLE_NAME", "PKCOLUMN_NAME",
            "FKTABLE_CAT", "FKTABLE_SCHEM", "FKTABLE_NAME", "FKCOLUMN_NAME",
            "KEY_SEQ", "UPDATE_RULE", "DELETE_RULE", "FK_NAME", "PK_NAME",
            "DEFERRABILITY"};

    @Override
    public ResultSet getIndexInfo(String catalog, String schema, String table, boolean unique,
                                  boolean approximate) throws SQLException {
        List<Object[]> rows = new ArrayList<>();
        JdbcResult r = connection.executeMeta(
                "SELECT table_schema, table_name, index_name, column_name, is_unique "
                        + "FROM information_schema.indexes");
        // #51：ORDINAL_POSITION 按索引重置（table 为 null 全表列举时跨索引连续递增是错的）
        String prevKey = null;
        int seq = 1;
        for (Object[] row : r.rows) {
            String db = str(row[0]);
            String t = str(row[1]);
            String indexName = str(row[2]);
            String col = str(row[3]);
            String isUnique = str(row[4]);
            if (!catalogMatches(db, catalog)) {
                continue;
            }
            if (schema != null && !schema.isEmpty() && !schema.equalsIgnoreCase(db)) {
                continue;
            }
            if (table != null && !eq(table, t)) {
                continue;
            }
            if (unique && !"Y".equalsIgnoreCase(isUnique)) {
                continue;
            }
            String key = db + "\u0000" + t + "\u0000" + indexName;
            if (!key.equals(prevKey)) {
                prevKey = key;
                seq = 1;
            }
            rows.add(new Object[]{db, null, t, !"Y".equalsIgnoreCase(isUnique),
                    null, indexName, (short) 1, seq, col, null, null, null, null});
            seq++;
        }
        return rs(INDEX_INFO_COLS, INDEX_INFO_TYPES, rows);
    }

    private static final String[] INDEX_INFO_COLS = {
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "NON_UNIQUE", "INDEX_QUALIFIER",
            "INDEX_NAME", "TYPE", "ORDINAL_POSITION", "COLUMN_NAME",
            "ASC_OR_DESC", "CARDINALITY", "PAGES", "FILTER_CONDITION"};
    private static final String[] INDEX_INFO_TYPES = {
            "VARCHAR", "VARCHAR", "VARCHAR", "BOOLEAN", "VARCHAR",
            "VARCHAR", "SMALLINT", "SMALLINT", "VARCHAR",
            "VARCHAR", "INT", "INT", "VARCHAR"};

    @Override
    public ResultSet getUDTs(String catalog, String schemaPattern, String typeNamePattern, int[] types)
            throws SQLException {
        return emptyRs(new String[]{
                "TYPE_CAT", "TYPE_SCHEM", "TYPE_NAME", "CLASS_NAME",
                "DATA_TYPE", "REMARKS", "BASE_TYPE"});
    }

    @Override
    public ResultSet getSuperTypes(String catalog, String schemaPattern, String typeNamePattern)
            throws SQLException {
        return emptyRs(new String[]{"TYPE_CAT", "TYPE_SCHEM", "TYPE_NAME",
                "SUPERTYPE_CAT", "SUPERTYPE_SCHEM", "SUPERTYPE_NAME"});
    }

    @Override
    public ResultSet getSuperTables(String catalog, String schemaPattern, String tableNamePattern)
            throws SQLException {
        return emptyRs(new String[]{"TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME",
                "SUPERTABLE_NAME"});
    }

    @Override
    public ResultSet getAttributes(String catalog, String schemaPattern, String typeNamePattern,
                                   String attributeNamePattern) throws SQLException {
        return emptyRs(new String[]{
                "TYPE_CAT", "TYPE_SCHEM", "TYPE_NAME", "ATTR_NAME", "DATA_TYPE",
                "ATTR_TYPE_NAME", "ATTR_SIZE", "DECIMAL_DIGITS", "NUM_PREC_RADIX",
                "NULLABLE", "REMARKS", "ATTR_DEF", "SQL_DATA_TYPE", "SQL_DATETIME_SUB",
                "CHAR_OCTET_LENGTH", "ORDINAL_POSITION", "IS_NULLABLE", "SCOPE_CATALOG",
                "SCOPE_SCHEMA", "SCOPE_TABLE", "SOURCE_DATA_TYPE"});
    }

    @Override
    public ResultSet getClientInfoProperties() throws SQLException {
        return emptyRs(new String[]{"NAME", "MAX_LEN", "DEFAULT_VALUE", "DESCRIPTION"});
    }

    @Override
    public ResultSet getPseudoColumns(String catalog, String schemaPattern, String tableNamePattern,
                                      String columnNamePattern) throws SQLException {
        return emptyRs(new String[]{
                "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME",
                "DATA_TYPE", "COLUMN_SIZE", "DECIMAL_DIGITS", "NUM_PREC_RADIX",
                "COLUMN_USAGE", "REMARKS", "CHAR_OCTET_LENGTH", "IS_NULLABLE"});
    }

    // ==================== 能力声明 ====================

    @Override
    public boolean allProceduresAreCallable() {
        return false;
    }

    @Override
    public boolean allTablesAreSelectable() {
        return true;
    }

    @Override
    public boolean nullsAreSortedHigh() {
        return false; // NULL 视为最小值（升序排最前），排序低位而非高位
    }

    @Override
    public boolean nullsAreSortedLow() {
        return true;
    }

    @Override
    public boolean nullsAreSortedAtStart() {
        return false;
    }

    @Override
    public boolean nullsAreSortedAtEnd() {
        return false;
    }

    @Override
    public boolean usesLocalFiles() {
        return true;
    }

    @Override
    public boolean usesLocalFilePerTable() {
        return false;
    }

    @Override
    public boolean supportsMixedCaseIdentifiers() {
        return false; // 标识符统一小写存储、大小写不敏感（即使反引号转义也归一化）
    }

    @Override
    public boolean storesUpperCaseIdentifiers() {
        return false;
    }

    @Override
    public boolean storesLowerCaseIdentifiers() {
        return true;
    }

    @Override
    public boolean storesMixedCaseIdentifiers() {
        return false;
    }

    @Override
    public boolean supportsMixedCaseQuotedIdentifiers() {
        return false;
    }

    @Override
    public boolean storesUpperCaseQuotedIdentifiers() {
        return false;
    }

    @Override
    public boolean storesLowerCaseQuotedIdentifiers() {
        return true;
    }

    @Override
    public boolean storesMixedCaseQuotedIdentifiers() {
        return false;
    }

    @Override
    public String getIdentifierQuoteString() {
        return "`";
    }

    @Override
    public String getSQLKeywords() {
        return "";
    }

    @Override
    public String getNumericFunctions() {
        return "";
    }

    @Override
    public String getStringFunctions() {
        return "";
    }

    @Override
    public String getSystemFunctions() {
        return "";
    }

    @Override
    public String getTimeDateFunctions() {
        return "";
    }

    @Override
    public String getSearchStringEscape() {
        return "\\";
    }

    @Override
    public String getExtraNameCharacters() {
        return "";
    }

    @Override
    public boolean supportsAlterTableWithAddColumn() {
        return connection.backend().supportsAlterTable(); // 引擎能力（row_mvcc/col_* 不支持，见 #18）
    }

    @Override
    public boolean supportsAlterTableWithDropColumn() {
        return connection.backend().supportsAlterTable();
    }

    @Override
    public boolean supportsColumnAliasing() {
        return true;
    }

    @Override
    public boolean nullPlusNonNullIsNull() {
        return true;
    }

    @Override
    public boolean supportsConvert() {
        return false;
    }

    @Override
    public boolean supportsConvert(int fromType, int toType) {
        return false;
    }

    @Override
    public boolean supportsTableCorrelationNames() {
        return true;
    }

    @Override
    public boolean supportsDifferentTableCorrelationNames() {
        return false;
    }

    @Override
    public boolean supportsExpressionsInOrderBy() {
        return true;
    }

    @Override
    public boolean supportsOrderByUnrelated() {
        return false;
    }

    @Override
    public boolean supportsGroupBy() {
        return true;
    }

    @Override
    public boolean supportsGroupByUnrelated() {
        return false;
    }

    @Override
    public boolean supportsGroupByBeyondSelect() {
        return false;
    }

    @Override
    public boolean supportsLikeEscapeClause() {
        return true;
    }

    @Override
    public boolean supportsMultipleResultSets() {
        return false;
    }

    @Override
    public boolean supportsMultipleTransactions() {
        return true;
    }

    @Override
    public boolean supportsNonNullableColumns() {
        return true;
    }

    @Override
    public boolean supportsMinimumSQLGrammar() {
        return true;
    }

    @Override
    public boolean supportsCoreSQLGrammar() {
        return false;
    }

    @Override
    public boolean supportsExtendedSQLGrammar() {
        return false;
    }

    @Override
    public boolean supportsANSI92EntryLevelSQL() {
        return true;
    }

    @Override
    public boolean supportsANSI92IntermediateSQL() {
        return false;
    }

    @Override
    public boolean supportsANSI92FullSQL() {
        return false;
    }

    @Override
    public boolean supportsIntegrityEnhancementFacility() {
        return false;
    }

    @Override
    public boolean supportsOuterJoins() {
        return true;
    }

    @Override
    public boolean supportsFullOuterJoins() {
        return false;
    }

    @Override
    public boolean supportsLimitedOuterJoins() {
        return true;
    }

    @Override
    public String getSchemaTerm() {
        return "schema";
    }

    @Override
    public String getProcedureTerm() {
        return "procedure";
    }

    @Override
    public String getCatalogTerm() {
        return "catalog";
    }

    @Override
    public boolean isCatalogAtStart() {
        return true;
    }

    @Override
    public String getCatalogSeparator() {
        return ".";
    }

    @Override
    public boolean supportsSchemasInDataManipulation() {
        return false;
    }

    @Override
    public boolean supportsSchemasInProcedureCalls() {
        return false;
    }

    @Override
    public boolean supportsSchemasInTableDefinitions() {
        return false;
    }

    @Override
    public boolean supportsSchemasInIndexDefinitions() {
        return false;
    }

    @Override
    public boolean supportsSchemasInPrivilegeDefinitions() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInDataManipulation() {
        return true; // P28：db.table 限定名可在 DML 中使用（数据库即目录）
    }

    @Override
    public boolean supportsCatalogsInProcedureCalls() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInTableDefinitions() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInIndexDefinitions() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInPrivilegeDefinitions() {
        return false;
    }

    @Override
    public boolean supportsPositionedDelete() {
        return false;
    }

    @Override
    public boolean supportsPositionedUpdate() {
        return false;
    }

    @Override
    public boolean supportsSelectForUpdate() {
        return false;
    }

    @Override
    public boolean supportsStoredProcedures() {
        return true; // P21：CREATE PROCEDURE/FUNCTION + CALL（经 Statement 执行）
    }

    @Override
    public boolean supportsSubqueriesInComparisons() {
        return false;
    }

    @Override
    public boolean supportsSubqueriesInExists() {
        return false;
    }

    @Override
    public boolean supportsSubqueriesInIns() {
        return false;
    }

    @Override
    public boolean supportsSubqueriesInQuantifieds() {
        return false;
    }

    @Override
    public boolean supportsCorrelatedSubqueries() {
        return false;
    }

    @Override
    public boolean supportsUnion() {
        return false;
    }

    @Override
    public boolean supportsUnionAll() {
        return false;
    }

    @Override
    public boolean supportsOpenCursorsAcrossCommit() {
        return true;
    }

    @Override
    public boolean supportsOpenCursorsAcrossRollback() {
        return true;
    }

    @Override
    public boolean supportsOpenStatementsAcrossCommit() {
        return true;
    }

    @Override
    public boolean supportsOpenStatementsAcrossRollback() {
        return true;
    }

    @Override
    public int getMaxBinaryLiteralLength() {
        return 0;
    }

    @Override
    public int getMaxCharLiteralLength() {
        return 0;
    }

    @Override
    public int getMaxColumnNameLength() {
        return 0;
    }

    @Override
    public int getMaxColumnsInGroupBy() {
        return 0;
    }

    @Override
    public int getMaxColumnsInIndex() {
        return 0;
    }

    @Override
    public int getMaxColumnsInOrderBy() {
        return 0;
    }

    @Override
    public int getMaxColumnsInSelect() {
        return 0;
    }

    @Override
    public int getMaxColumnsInTable() {
        return 0;
    }

    @Override
    public int getMaxConnections() {
        return 0;
    }

    @Override
    public int getMaxCursorNameLength() {
        return 0;
    }

    @Override
    public int getMaxIndexLength() {
        return 0;
    }

    @Override
    public int getMaxSchemaNameLength() {
        return 0;
    }

    @Override
    public int getMaxProcedureNameLength() {
        return 0;
    }

    @Override
    public int getMaxCatalogNameLength() {
        return 0;
    }

    @Override
    public int getMaxRowSize() {
        return 0;
    }

    @Override
    public boolean doesMaxRowSizeIncludeBlobs() {
        return true;
    }

    @Override
    public int getMaxStatementLength() {
        return 0;
    }

    @Override
    public int getMaxStatements() {
        return 0;
    }

    @Override
    public int getMaxTableNameLength() {
        return 0;
    }

    @Override
    public int getMaxTablesInSelect() {
        return 0;
    }

    @Override
    public int getMaxUserNameLength() {
        return 0;
    }

    @Override
    public boolean supportsTransactions() {
        return true;
    }

    @Override
    public boolean supportsTransactionIsolationLevel(int level) {
        return level == Connection.TRANSACTION_READ_COMMITTED
                || level == Connection.TRANSACTION_REPEATABLE_READ;
    }

    @Override
    public boolean supportsDataDefinitionAndDataManipulationTransactions() {
        return false;
    }

    @Override
    public boolean supportsDataManipulationTransactionsOnly() {
        return false;
    }

    @Override
    public boolean dataDefinitionCausesTransactionCommit() {
        return true; // P22：DDL 隐式提交活动事务（MySQL 语义）
    }

    @Override
    public boolean dataDefinitionIgnoredInTransactions() {
        return false;
    }

    @Override
    public boolean supportsResultSetType(int type) {
        return type == ResultSet.TYPE_FORWARD_ONLY || type == ResultSet.TYPE_SCROLL_INSENSITIVE;
    }

    @Override
    public boolean supportsResultSetConcurrency(int type, int concurrency) {
        return supportsResultSetType(type) && concurrency == ResultSet.CONCUR_READ_ONLY;
    }

    @Override
    public boolean ownUpdatesAreVisible(int type) {
        return false;
    }

    @Override
    public boolean ownDeletesAreVisible(int type) {
        return false;
    }

    @Override
    public boolean ownInsertsAreVisible(int type) {
        return false;
    }

    @Override
    public boolean othersUpdatesAreVisible(int type) {
        return false;
    }

    @Override
    public boolean othersDeletesAreVisible(int type) {
        return false;
    }

    @Override
    public boolean othersInsertsAreVisible(int type) {
        return false;
    }

    @Override
    public boolean updatesAreDetected(int type) {
        return false;
    }

    @Override
    public boolean deletesAreDetected(int type) {
        return false;
    }

    @Override
    public boolean insertsAreDetected(int type) {
        return false;
    }

    @Override
    public boolean supportsBatchUpdates() {
        return true;
    }

    @Override
    public boolean supportsSavepoints() {
        return false;
    }

    @Override
    public boolean supportsNamedParameters() {
        return false;
    }

    @Override
    public boolean supportsMultipleOpenResults() {
        return false; // 无 CallableStatement / 存储过程多结果集
    }

    @Override
    public boolean supportsGetGeneratedKeys() {
        return false;
    }

    @Override
    public boolean supportsResultSetHoldability(int holdability) {
        return holdability == ResultSet.HOLD_CURSORS_OVER_COMMIT
                || holdability == ResultSet.CLOSE_CURSORS_AT_COMMIT;
    }

    @Override
    public boolean locatorsUpdateCopy() {
        return false;
    }

    @Override
    public boolean supportsStatementPooling() {
        return false;
    }

    @Override
    public boolean supportsStoredFunctionsUsingCallSyntax() {
        return false;
    }

    @Override
    public boolean autoCommitFailureClosesAllResultSets() {
        return false;
    }

    // ==================== 工具 ====================

    private ResultSet rs(String[] cols, String[] types, List<Object[]> rows) {
        return DiatomResultSet.of(cols, types, rows);
    }

    /** 规范化元数据值：null → 空串；否则字符串化。 */
    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    /** catalog（JDBC 库名）精确匹配：null/空 = 全部通过。 */
    private static boolean catalogMatches(String db, String catalog) {
        return catalog == null || catalog.isEmpty() || catalog.equalsIgnoreCase(db);
    }

    /** 忽略大小写的字符串相等（任一侧 null 视为不匹配）。 */
    private static boolean eq(String a, String b) {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }

    private ResultSet emptyRs(String[] cols) {
        String[] types = new String[cols.length];
        Arrays.fill(types, "VARCHAR");
        return rs(cols, types, new ArrayList<Object[]>());
    }

    private static boolean containsIgnoreCase(String[] arr, String target) {
        for (String s : arr) {
            if (s != null && s.equalsIgnoreCase(target)) {
                return true;
            }
        }
        return false;
    }

    /**
     * SQL LIKE 模式（% 与 _）→ 大小写不敏感正则匹配；pattern 为 null/空 视为全部匹配。
     * 注意不能对 {@code Pattern.quote} 产生的 {@code \Q...\E} 做 toLowerCase（会把转义标记
     * 变成非法转义序列）。
     */
    private static boolean like(String value, String pattern) {
        if (pattern == null || pattern.isEmpty() || value == null) {
            return true;
        }
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '%') {
                regex.append(".*");
            } else if (c == '_') {
                regex.append('.');
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return java.util.regex.Pattern.compile(regex.toString(),
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(value).matches();
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return (T) this;
        }
        throw new SQLException("not a wrapper for " + iface.getName());
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return iface.isInstance(this);
    }
}
