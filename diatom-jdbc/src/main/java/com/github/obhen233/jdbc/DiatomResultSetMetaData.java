package com.github.obhen233.jdbc;

import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;

/** DiatomDB 结果集元数据（P11）：由 {@link JdbcResult} 的列名/列类型推导。 */
public final class DiatomResultSetMetaData implements ResultSetMetaData {

    private final java.util.List<String> columns;
    private final java.util.List<String> types;

    DiatomResultSetMetaData(JdbcResult data) {
        this.columns = data.columns;
        this.types = data.types;
    }

    private String typeName(int column) throws SQLException {
        check(column);
        String t = types.get(column - 1);
        return t == null || t.isEmpty() ? "OTHER" : t;
    }

    private void check(int column) throws SQLException {
        if (column < 1 || column > columns.size()) {
            throw new SQLException("invalid column index: " + column);
        }
    }

    @Override
    public int getColumnCount() {
        return columns.size();
    }

    @Override
    public String getColumnName(int column) throws SQLException {
        check(column);
        return columns.get(column - 1);
    }

    @Override
    public String getColumnLabel(int column) throws SQLException {
        return getColumnName(column);
    }

    @Override
    public int getColumnType(int column) throws SQLException {
        return JdbcTypes.toSqlType(typeName(column));
    }

    @Override
    public String getColumnTypeName(int column) throws SQLException {
        return typeName(column);
    }

    @Override
    public int getColumnDisplaySize(int column) throws SQLException {
        return JdbcTypes.displaySize(typeName(column));
    }

    @Override
    public int getPrecision(int column) throws SQLException {
        switch (getColumnType(column)) {
            case Types.BIGINT:
                return 19;
            case Types.INTEGER:
                return 10;
            case Types.FLOAT:
                return 24;
            case Types.DOUBLE:
                return 53;
            default:
                return 0;
        }
    }

    @Override
    public int getScale(int column) {
        return 0;
    }

    @Override
    public int isNullable(int column) {
        return ResultSetMetaData.columnNullableUnknown;
    }

    @Override
    public boolean isAutoIncrement(int column) {
        return false;
    }

    @Override
    public boolean isCaseSensitive(int column) {
        return true;
    }

    @Override
    public boolean isSearchable(int column) {
        return true;
    }

    @Override
    public boolean isCurrency(int column) {
        return false;
    }

    @Override
    public boolean isSigned(int column) throws SQLException {
        switch (getColumnType(column)) {
            case Types.BIGINT:
            case Types.INTEGER:
            case Types.FLOAT:
            case Types.DOUBLE:
                return true;
            default:
                return false;
        }
    }

    @Override
    public String getTableName(int column) {
        return "";
    }

    @Override
    public String getSchemaName(int column) {
        return "";
    }

    @Override
    public String getCatalogName(int column) {
        return "";
    }

    @Override
    public boolean isReadOnly(int column) {
        return true;
    }

    @Override
    public boolean isWritable(int column) {
        return false;
    }

    @Override
    public boolean isDefinitelyWritable(int column) {
        return false;
    }

    @Override
    public String getColumnClassName(int column) throws SQLException {
        switch (getColumnType(column)) {
            case Types.BIGINT:
            case Types.INTEGER:
                return "java.lang.Long";
            case Types.FLOAT:
            case Types.DOUBLE:
                return "java.lang.Double";
            case Types.VARCHAR:
                return "java.lang.String";
            case Types.VARBINARY:
                return "[B";
            case Types.BOOLEAN:
                return "java.lang.Boolean";
            default:
                return "java.lang.Object";
        }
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
