package com.github.obhen233.jdbc;

import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.net.URL;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Date;
import java.sql.NClob;
import java.sql.Ref;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.RowId;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLWarning;
import java.sql.SQLXML;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * DiatomDB JDBC 结果集（P11）：{@link JdbcResult} 的游标包装。
 * <p>
 * 类型 {@code TYPE_SCROLL_INSENSITIVE}（前向/后向/绝对/相对定位都可用）、并发
 * {@code CONCUR_READ_ONLY}（更新类方法抛 SQLException）。值为规范化类型
 * Long/Double/String/byte[]/Boolean/null，各 getter 做宽松转换。
 */
public final class DiatomResultSet implements ResultSet {

    private final DiatomStatement statement;
    private final JdbcResult data;
    private final Map<String, Integer> colIndex = new HashMap<>();
    // B17：迭代与 close 可能跨线程（连接池校验/超时线程），游标状态与关闭标记须 volatile
    private volatile int cursor = -1; // -1=beforeFirst；rows.size()=afterLast
    private volatile boolean wasNull;
    private volatile boolean closed;

    DiatomResultSet(DiatomStatement statement, JdbcResult data) {
        this.statement = statement;
        this.data = data;
        for (int i = 0; i < data.columns.size(); i++) {
            // B17：重复列名取首列（putIfAbsent 保留先出现的映射；put 会覆盖成末列）
            colIndex.putIfAbsent(data.columns.get(i).toLowerCase(Locale.ROOT), i);
        }
    }

    /** 从显式列定义 + 行数据构建结果集（元数据/生成键用，无归属语句）。 */
    static DiatomResultSet of(String[] columnNames, String[] columnTypes, List<Object[]> rows) {
        return new DiatomResultSet(null, JdbcResult.query(
                java.util.Arrays.asList(columnNames), java.util.Arrays.asList(columnTypes), rows));
    }

    // ==================== 内部 ====================

    private void checkOpen() throws SQLException {
        if (closed) {
            throw new SQLException("result set is closed");
        }
    }

    private int currentRow() throws SQLException {
        checkOpen();
        if (cursor < 0 || cursor >= data.rows.size()) {
            throw new SQLException("no current row (result set is beforeFirst/afterLast)");
        }
        return cursor;
    }

    private Object value(int columnIndex) throws SQLException {
        checkOpen();
        if (columnIndex < 1 || columnIndex > data.columns.size()) {
            throw new SQLException("invalid column index: " + columnIndex);
        }
        Object v = data.rows.get(currentRow())[columnIndex - 1];
        wasNull = v == null;
        return v;
    }

    private Object value(String columnLabel) throws SQLException {
        return value(findColumn(columnLabel));
    }

    private static double toDouble(Object v) throws SQLException {
        if (v == null) {
            return 0;
        }
        if (v instanceof Number) {
            return ((Number) v).doubleValue();
        }
        if (v instanceof Boolean) {
            return (Boolean) v ? 1 : 0;
        }
        if (v instanceof String) {
            try {
                return Double.parseDouble(((String) v).trim());
            } catch (NumberFormatException e) {
                throw new SQLException("cannot convert '" + v + "' to a number");
            }
        }
        throw new SQLException("cannot convert " + v.getClass().getName() + " to a number");
    }

    private static long toLong(Object v) throws SQLException {
        if (v == null) {
            return 0;
        }
        if (v instanceof Long) {
            return (Long) v;
        }
        if (v instanceof Integer) {
            return (Integer) v;
        }
        if (v instanceof Short || v instanceof Byte) {
            return ((Number) v).longValue();
        }
        return doubleToLong(toDouble(v));
    }

    /** B17：double → long 显式边界检查（NaN/(int)NaN=0 与越界静默截断都改为报错）。 */
    private static long doubleToLong(double d) throws SQLException {
        if (Double.isNaN(d)) {
            throw new SQLException("NaN cannot be converted to a long");
        }
        if (d >= 9.223372036854776E18 || d < -9.223372036854776E18) {
            throw new SQLException("value " + d + " is out of LONG range");
        }
        return (long) d;
    }

    /** B17：long → int 越界检查（避免静默截断）。 */
    private static int toInt(Object v) throws SQLException {
        long l = toLong(v);
        if (l > Integer.MAX_VALUE || l < Integer.MIN_VALUE) {
            throw new SQLException("value " + l + " is out of INT range");
        }
        return (int) l;
    }

    /** B17：long → short 越界检查。 */
    private static short toShort(Object v) throws SQLException {
        long l = toLong(v);
        if (l > Short.MAX_VALUE || l < Short.MIN_VALUE) {
            throw new SQLException("value " + l + " is out of SMALLINT range");
        }
        return (short) l;
    }

    /** B17：long → byte 越界检查。 */
    private static byte toByte(Object v) throws SQLException {
        long l = toLong(v);
        if (l > Byte.MAX_VALUE || l < Byte.MIN_VALUE) {
            throw new SQLException("value " + l + " is out of TINYINT range");
        }
        return (byte) l;
    }

    private static String toText(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof byte[]) {
            return new String((byte[]) v, java.nio.charset.StandardCharsets.UTF_8);
        }
        if (v instanceof Double) {
            double d = (Double) v;
            if (d == Math.rint(d) && !Double.isInfinite(d) && Math.abs(d) < 1e15) {
                return Long.toString((long) d);
            }
            return Double.toString(d);
        }
        return String.valueOf(v);
    }

    // ==================== 游标导航 ====================

    @Override
    public boolean next() throws SQLException {
        checkOpen();
        if (cursor < data.rows.size()) {
            cursor++;
        }
        return cursor < data.rows.size();
    }

    @Override
    public boolean previous() throws SQLException {
        checkOpen();
        if (cursor >= 0) {
            cursor--;
        }
        return cursor >= 0;
    }

    @Override
    public boolean absolute(int row) throws SQLException {
        checkOpen();
        if (row > 0) {
            cursor = row - 1;
        } else if (row < 0) {
            cursor = data.rows.size() + row;
        } else {
            cursor = -1;
        }
        return cursor >= 0 && cursor < data.rows.size();
    }

    @Override
    public boolean relative(int rows) throws SQLException {
        checkOpen();
        int target;
        if (cursor < 0) {
            target = rows > 0 ? rows - 1 : -1;
        } else if (cursor >= data.rows.size()) {
            target = rows < 0 ? data.rows.size() + rows : data.rows.size();
        } else {
            target = cursor + rows;
        }
        cursor = target;
        return cursor >= 0 && cursor < data.rows.size();
    }

    @Override
    public void beforeFirst() throws SQLException {
        checkOpen();
        cursor = -1;
    }

    @Override
    public void afterLast() throws SQLException {
        checkOpen();
        cursor = data.rows.size();
    }

    @Override
    public boolean first() throws SQLException {
        checkOpen();
        cursor = data.rows.isEmpty() ? -1 : 0;
        return !data.rows.isEmpty();
    }

    @Override
    public boolean last() throws SQLException {
        checkOpen();
        cursor = data.rows.size() - 1;
        return !data.rows.isEmpty();
    }

    @Override
    public boolean isBeforeFirst() {
        return cursor < 0 && !data.rows.isEmpty();
    }

    @Override
    public boolean isAfterLast() {
        return cursor >= data.rows.size() && !data.rows.isEmpty();
    }

    @Override
    public boolean isFirst() {
        return !data.rows.isEmpty() && cursor == 0;
    }

    @Override
    public boolean isLast() {
        return !data.rows.isEmpty() && cursor == data.rows.size() - 1;
    }

    @Override
    public int getRow() {
        return (cursor < 0 || cursor >= data.rows.size()) ? 0 : cursor + 1;
    }

    // ==================== 定位 ====================

    @Override
    public int findColumn(String columnLabel) throws SQLException {
        Integer i = colIndex.get(columnLabel.toLowerCase(Locale.ROOT));
        if (i == null) {
            throw new SQLException("no such column: " + columnLabel);
        }
        return i + 1;
    }

    // ==================== getter（按列号） ====================

    @Override
    public String getString(int columnIndex) throws SQLException {
        return toText(value(columnIndex));
    }

    @Override
    public String getString(String columnLabel) throws SQLException {
        return getString(findColumn(columnLabel));
    }

    @Override
    public int getInt(int columnIndex) throws SQLException {
        return toInt(value(columnIndex));
    }

    @Override
    public int getInt(String columnLabel) throws SQLException {
        return getInt(findColumn(columnLabel));
    }

    @Override
    public long getLong(int columnIndex) throws SQLException {
        return toLong(value(columnIndex));
    }

    @Override
    public long getLong(String columnLabel) throws SQLException {
        return getLong(findColumn(columnLabel));
    }

    @Override
    public short getShort(int columnIndex) throws SQLException {
        return toShort(value(columnIndex));
    }

    @Override
    public short getShort(String columnLabel) throws SQLException {
        return getShort(findColumn(columnLabel));
    }

    @Override
    public byte getByte(int columnIndex) throws SQLException {
        return toByte(value(columnIndex));
    }

    @Override
    public byte getByte(String columnLabel) throws SQLException {
        return getByte(findColumn(columnLabel));
    }

    @Override
    public double getDouble(int columnIndex) throws SQLException {
        return toDouble(value(columnIndex));
    }

    @Override
    public double getDouble(String columnLabel) throws SQLException {
        return getDouble(findColumn(columnLabel));
    }

    @Override
    public float getFloat(int columnIndex) throws SQLException {
        return (float) toDouble(value(columnIndex));
    }

    @Override
    public float getFloat(String columnLabel) throws SQLException {
        return getFloat(findColumn(columnLabel));
    }

    @Override
    public boolean getBoolean(int columnIndex) throws SQLException {
        Object v = value(columnIndex);
        if (v == null) {
            return false;
        }
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        if (v instanceof Long) {
            return (Long) v != 0;
        }
        if (v instanceof Double) {
            return (Double) v != 0;
        }
        String s = String.valueOf(v).trim();
        return "true".equalsIgnoreCase(s) || "1".equals(s) || "yes".equalsIgnoreCase(s);
    }

    @Override
    public boolean getBoolean(String columnLabel) throws SQLException {
        return getBoolean(findColumn(columnLabel));
    }

    @Override
    public BigDecimal getBigDecimal(int columnIndex) throws SQLException {
        Object v = value(columnIndex);
        if (v == null) {
            return null;
        }
        if (v instanceof BigDecimal) {
            return (BigDecimal) v;
        }
        // B11：整型/浮点分别精确构造，避免统一走 toDouble 丢精度（>2^53 的长整型）
        if (v instanceof Long) {
            return BigDecimal.valueOf((Long) v);
        }
        if (v instanceof Integer) {
            return BigDecimal.valueOf((Integer) v);
        }
        if (v instanceof Double) {
            return BigDecimal.valueOf((Double) v);
        }
        if (v instanceof String) {
            try {
                return new BigDecimal(((String) v).trim());
            } catch (NumberFormatException e) {
                throw new SQLException("cannot convert '" + v + "' to BigDecimal");
            }
        }
        return BigDecimal.valueOf(toDouble(v));
    }

    @Override
    public BigDecimal getBigDecimal(String columnLabel) throws SQLException {
        return getBigDecimal(findColumn(columnLabel));
    }

    @Override
    public BigDecimal getBigDecimal(int columnIndex, int scale) throws SQLException {
        BigDecimal bd = getBigDecimal(columnIndex);
        return bd == null ? null : bd.setScale(scale, java.math.RoundingMode.HALF_UP);
    }

    @Override
    public BigDecimal getBigDecimal(String columnLabel, int scale) throws SQLException {
        return getBigDecimal(findColumn(columnLabel), scale);
    }

    @Override
    public byte[] getBytes(int columnIndex) throws SQLException {
        Object v = value(columnIndex);
        if (v == null) {
            return null;
        }
        if (v instanceof byte[]) {
            return ((byte[]) v).clone();
        }
        return String.valueOf(v).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    @Override
    public byte[] getBytes(String columnLabel) throws SQLException {
        return getBytes(findColumn(columnLabel));
    }

    @Override
    public Object getObject(int columnIndex) throws SQLException {
        return value(columnIndex);
    }

    @Override
    public Object getObject(String columnLabel) throws SQLException {
        return value(columnLabel);
    }

    @Override
    public Object getObject(int columnIndex, Map<String, Class<?>> map) throws SQLException {
        return getObject(columnIndex);
    }

    @Override
    public Object getObject(String columnLabel, Map<String, Class<?>> map) throws SQLException {
        return getObject(columnLabel);
    }

    @Override
    public Date getDate(int columnIndex) throws SQLException {
        return toDate(value(columnIndex), Date.class, 0);
    }

    @Override
    public Date getDate(String columnLabel) throws SQLException {
        return getDate(findColumn(columnLabel));
    }

    @Override
    public Date getDate(int columnIndex, Calendar cal) throws SQLException {
        return toDate(value(columnIndex), Date.class, 0);
    }

    @Override
    public Date getDate(String columnLabel, Calendar cal) throws SQLException {
        return getDate(findColumn(columnLabel), cal);
    }

    @Override
    public Time getTime(int columnIndex) throws SQLException {
        return toDate(value(columnIndex), Time.class, 0);
    }

    @Override
    public Time getTime(String columnLabel) throws SQLException {
        return getTime(findColumn(columnLabel));
    }

    @Override
    public Time getTime(int columnIndex, Calendar cal) throws SQLException {
        return toDate(value(columnIndex), Time.class, 0);
    }

    @Override
    public Time getTime(String columnLabel, Calendar cal) throws SQLException {
        return getTime(findColumn(columnLabel), cal);
    }

    @Override
    public Timestamp getTimestamp(int columnIndex) throws SQLException {
        return toDate(value(columnIndex), Timestamp.class, 0);
    }

    @Override
    public Timestamp getTimestamp(String columnLabel) throws SQLException {
        return getTimestamp(findColumn(columnLabel));
    }

    @Override
    public Timestamp getTimestamp(int columnIndex, Calendar cal) throws SQLException {
        return toDate(value(columnIndex), Timestamp.class, 0);
    }

    @Override
    public Timestamp getTimestamp(String columnLabel, Calendar cal) throws SQLException {
        return getTimestamp(findColumn(columnLabel), cal);
    }

    private static <T extends java.util.Date> T toDate(Object v, Class<T> type, int unused)
            throws SQLException {
        if (v == null) {
            return null;
        }
        if (v instanceof java.util.Date && type.isInstance(v)) {
            return type.cast(v);
        }
        String s = toText(v);
        try {
            if (type == Timestamp.class) {
                return type.cast(Timestamp.valueOf(s));
            }
            if (type == Date.class) {
                return type.cast(Date.valueOf(s.length() > 10 ? s.substring(0, 10) : s));
            }
            // Time
            return type.cast(Time.valueOf(s));
        } catch (IllegalArgumentException e) {
            throw new SQLException("cannot convert '" + s + "' to " + type.getSimpleName());
        }
    }

    @Override
    public boolean wasNull() {
        return wasNull;
    }

    // ==================== 元数据 ====================

    @Override
    public ResultSetMetaData getMetaData() {
        return new DiatomResultSetMetaData(data);
    }

    @Override
    public Statement getStatement() {
        return statement;
    }

    @Override
    public int getType() {
        return ResultSet.TYPE_SCROLL_INSENSITIVE;
    }

    @Override
    public int getConcurrency() {
        return ResultSet.CONCUR_READ_ONLY;
    }

    @Override
    public int getHoldability() {
        return ResultSet.HOLD_CURSORS_OVER_COMMIT;
    }

    @Override
    public int getFetchSize() {
        return 0;
    }

    @Override
    public void setFetchSize(int rows) {
        // 忽略（内存结果集）
    }

    @Override
    public int getFetchDirection() {
        return ResultSet.FETCH_FORWARD;
    }

    @Override
    public void setFetchDirection(int direction) throws SQLException {
        if (direction != ResultSet.FETCH_FORWARD && direction != ResultSet.FETCH_REVERSE) {
            throw new SQLException("unsupported fetch direction: " + direction);
        }
    }

    @Override
    public SQLWarning getWarnings() {
        return null;
    }

    @Override
    public void clearWarnings() {
        // 无警告
    }

    // ==================== 生命周期 ====================

    @Override
    public synchronized void close() throws SQLException {
        if (closed) {
            return;
        }
        closeInternal();
        if (statement != null) {
            statement.resultSetClosed(this);
        }
    }

    /** 关闭（不通知语句，供语句/连接批量关闭时避免递归）。 */
    synchronized void closeInternal() {
        closed = true;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    // ==================== 只读：更新类方法 ====================

    private void readOnly() throws SQLException {
        throw new SQLException("result set is read-only (CONCUR_READ_ONLY)");
    }

    @Override
    public void updateString(int columnIndex, String x) throws SQLException { readOnly(); }

    @Override
    public void updateString(String columnLabel, String x) throws SQLException { readOnly(); }

    @Override
    public void updateInt(int columnIndex, int x) throws SQLException { readOnly(); }

    @Override
    public void updateInt(String columnLabel, int x) throws SQLException { readOnly(); }

    @Override
    public void updateLong(int columnIndex, long x) throws SQLException { readOnly(); }

    @Override
    public void updateLong(String columnLabel, long x) throws SQLException { readOnly(); }

    @Override
    public void updateDouble(int columnIndex, double x) throws SQLException { readOnly(); }

    @Override
    public void updateDouble(String columnLabel, double x) throws SQLException { readOnly(); }

    @Override
    public void updateFloat(int columnIndex, float x) throws SQLException { readOnly(); }

    @Override
    public void updateFloat(String columnLabel, float x) throws SQLException { readOnly(); }

    @Override
    public void updateShort(int columnIndex, short x) throws SQLException { readOnly(); }

    @Override
    public void updateShort(String columnLabel, short x) throws SQLException { readOnly(); }

    @Override
    public void updateByte(int columnIndex, byte x) throws SQLException { readOnly(); }

    @Override
    public void updateByte(String columnLabel, byte x) throws SQLException { readOnly(); }

    @Override
    public void updateBoolean(int columnIndex, boolean x) throws SQLException { readOnly(); }

    @Override
    public void updateBoolean(String columnLabel, boolean x) throws SQLException { readOnly(); }

    @Override
    public void updateBigDecimal(int columnIndex, BigDecimal x) throws SQLException { readOnly(); }

    @Override
    public void updateBigDecimal(String columnLabel, BigDecimal x) throws SQLException { readOnly(); }

    @Override
    public void updateNull(int columnIndex) throws SQLException { readOnly(); }

    @Override
    public void updateNull(String columnLabel) throws SQLException { readOnly(); }

    @Override
    public void updateBytes(int columnIndex, byte[] x) throws SQLException { readOnly(); }

    @Override
    public void updateBytes(String columnLabel, byte[] x) throws SQLException { readOnly(); }

    @Override
    public void updateDate(int columnIndex, Date x) throws SQLException { readOnly(); }

    @Override
    public void updateDate(String columnLabel, Date x) throws SQLException { readOnly(); }

    @Override
    public void updateTime(int columnIndex, Time x) throws SQLException { readOnly(); }

    @Override
    public void updateTime(String columnLabel, Time x) throws SQLException { readOnly(); }

    @Override
    public void updateTimestamp(int columnIndex, Timestamp x) throws SQLException { readOnly(); }

    @Override
    public void updateTimestamp(String columnLabel, Timestamp x) throws SQLException { readOnly(); }

    @Override
    public void updateObject(int columnIndex, Object x) throws SQLException { readOnly(); }

    @Override
    public void updateObject(String columnLabel, Object x) throws SQLException { readOnly(); }

    @Override
    public void updateObject(int columnIndex, Object x, int scaleOrLength) throws SQLException { readOnly(); }

    @Override
    public void updateObject(String columnLabel, Object x, int scaleOrLength) throws SQLException { readOnly(); }

    @Override
    public void updateObject(int columnIndex, Object x, java.sql.SQLType targetSqlType) throws SQLException { readOnly(); }

    @Override
    public void updateObject(String columnLabel, Object x, java.sql.SQLType targetSqlType) throws SQLException { readOnly(); }

    @Override
    public void updateObject(int columnIndex, Object x, java.sql.SQLType targetSqlType, int scaleOrLength) throws SQLException { readOnly(); }

    @Override
    public void updateObject(String columnLabel, Object x, java.sql.SQLType targetSqlType, int scaleOrLength) throws SQLException { readOnly(); }

    @Override
    public void updateAsciiStream(int columnIndex, InputStream x) throws SQLException { readOnly(); }

    @Override
    public void updateAsciiStream(String columnLabel, InputStream x) throws SQLException { readOnly(); }

    @Override
    public void updateAsciiStream(int columnIndex, InputStream x, int length) throws SQLException { readOnly(); }

    @Override
    public void updateAsciiStream(String columnLabel, InputStream x, int length) throws SQLException { readOnly(); }

    @Override
    public void updateAsciiStream(int columnIndex, InputStream x, long length) throws SQLException { readOnly(); }

    @Override
    public void updateAsciiStream(String columnLabel, InputStream x, long length) throws SQLException { readOnly(); }

    @Override
    public void updateBinaryStream(int columnIndex, InputStream x) throws SQLException { readOnly(); }

    @Override
    public void updateBinaryStream(String columnLabel, InputStream x) throws SQLException { readOnly(); }

    @Override
    public void updateBinaryStream(int columnIndex, InputStream x, int length) throws SQLException { readOnly(); }

    @Override
    public void updateBinaryStream(String columnLabel, InputStream x, int length) throws SQLException { readOnly(); }

    @Override
    public void updateBinaryStream(int columnIndex, InputStream x, long length) throws SQLException { readOnly(); }

    @Override
    public void updateBinaryStream(String columnLabel, InputStream x, long length) throws SQLException { readOnly(); }

    @Override
    public void updateCharacterStream(int columnIndex, Reader x) throws SQLException { readOnly(); }

    @Override
    public void updateCharacterStream(String columnLabel, Reader x) throws SQLException { readOnly(); }

    @Override
    public void updateCharacterStream(int columnIndex, Reader x, int length) throws SQLException { readOnly(); }

    @Override
    public void updateCharacterStream(String columnLabel, Reader x, int length) throws SQLException { readOnly(); }

    @Override
    public void updateCharacterStream(int columnIndex, Reader x, long length) throws SQLException { readOnly(); }

    @Override
    public void updateCharacterStream(String columnLabel, Reader x, long length) throws SQLException { readOnly(); }

    @Override
    public void updateNString(int columnIndex, String nString) throws SQLException { readOnly(); }

    @Override
    public void updateNString(String columnLabel, String nString) throws SQLException { readOnly(); }

    @Override
    public void updateNCharacterStream(int columnIndex, Reader x) throws SQLException { readOnly(); }

    @Override
    public void updateNCharacterStream(String columnLabel, Reader x) throws SQLException { readOnly(); }

    @Override
    public void updateNCharacterStream(int columnIndex, Reader x, long length) throws SQLException { readOnly(); }

    @Override
    public void updateNCharacterStream(String columnLabel, Reader x, long length) throws SQLException { readOnly(); }

    @Override
    public void updateNClob(int columnIndex, NClob nClob) throws SQLException { readOnly(); }

    @Override
    public void updateNClob(String columnLabel, NClob nClob) throws SQLException { readOnly(); }

    @Override
    public void updateNClob(int columnIndex, Reader reader) throws SQLException { readOnly(); }

    @Override
    public void updateNClob(String columnLabel, Reader reader) throws SQLException { readOnly(); }

    @Override
    public void updateNClob(int columnIndex, Reader reader, long length) throws SQLException { readOnly(); }

    @Override
    public void updateNClob(String columnLabel, Reader reader, long length) throws SQLException { readOnly(); }

    @Override
    public void updateClob(int columnIndex, Clob x) throws SQLException { readOnly(); }

    @Override
    public void updateClob(String columnLabel, Clob x) throws SQLException { readOnly(); }

    @Override
    public void updateClob(int columnIndex, Reader reader) throws SQLException { readOnly(); }

    @Override
    public void updateClob(String columnLabel, Reader reader) throws SQLException { readOnly(); }

    @Override
    public void updateClob(int columnIndex, Reader reader, long length) throws SQLException { readOnly(); }

    @Override
    public void updateClob(String columnLabel, Reader reader, long length) throws SQLException { readOnly(); }

    @Override
    public void updateBlob(int columnIndex, Blob x) throws SQLException { readOnly(); }

    @Override
    public void updateBlob(String columnLabel, Blob x) throws SQLException { readOnly(); }

    @Override
    public void updateBlob(int columnIndex, InputStream inputStream) throws SQLException { readOnly(); }

    @Override
    public void updateBlob(String columnLabel, InputStream inputStream) throws SQLException { readOnly(); }

    @Override
    public void updateBlob(int columnIndex, InputStream inputStream, long length) throws SQLException { readOnly(); }

    @Override
    public void updateBlob(String columnLabel, InputStream inputStream, long length) throws SQLException { readOnly(); }

    @Override
    public void updateRef(int columnIndex, Ref x) throws SQLException { readOnly(); }

    @Override
    public void updateRef(String columnLabel, Ref x) throws SQLException { readOnly(); }

    @Override
    public void updateRowId(int columnIndex, RowId x) throws SQLException { readOnly(); }

    @Override
    public void updateRowId(String columnLabel, RowId x) throws SQLException { readOnly(); }

    @Override
    public void updateArray(int columnIndex, Array x) throws SQLException { readOnly(); }

    @Override
    public void updateArray(String columnLabel, Array x) throws SQLException { readOnly(); }

    @Override
    public void updateSQLXML(int columnIndex, SQLXML xmlObject) throws SQLException { readOnly(); }

    @Override
    public void updateSQLXML(String columnLabel, SQLXML xmlObject) throws SQLException { readOnly(); }

    @Override
    public void insertRow() throws SQLException {
        throw new SQLFeatureNotSupportedException("insertRow is not supported (read-only)");
    }

    @Override
    public void updateRow() throws SQLException {
        throw new SQLFeatureNotSupportedException("updateRow is not supported (read-only)");
    }

    @Override
    public void deleteRow() throws SQLException {
        throw new SQLFeatureNotSupportedException("deleteRow is not supported (read-only)");
    }

    @Override
    public void refreshRow() throws SQLException {
        throw new SQLFeatureNotSupportedException("refreshRow is not supported (read-only)");
    }

    @Override
    public void cancelRowUpdates() throws SQLException {
        throw new SQLFeatureNotSupportedException("cancelRowUpdates is not supported (read-only)");
    }

    @Override
    public void moveToInsertRow() throws SQLException {
        throw new SQLFeatureNotSupportedException("moveToInsertRow is not supported (read-only)");
    }

    @Override
    public void moveToCurrentRow() throws SQLException {
        throw new SQLFeatureNotSupportedException("moveToCurrentRow is not supported (read-only)");
    }

    @Override
    public boolean rowUpdated() {
        return false;
    }

    @Override
    public boolean rowInserted() {
        return false;
    }

    @Override
    public boolean rowDeleted() {
        return false;
    }

    @Override
    public String getCursorName() {
        return null;
    }

    // ==================== 不支持的 getter ====================

    @Override
    public InputStream getAsciiStream(int columnIndex) throws SQLException {
        throw new SQLFeatureNotSupportedException("stream getters are not supported");
    }

    @Override
    public InputStream getAsciiStream(String columnLabel) throws SQLException {
        throw new SQLFeatureNotSupportedException("stream getters are not supported");
    }

    @Override
    public InputStream getBinaryStream(int columnIndex) throws SQLException {
        throw new SQLFeatureNotSupportedException("stream getters are not supported");
    }

    @Override
    public InputStream getBinaryStream(String columnLabel) throws SQLException {
        throw new SQLFeatureNotSupportedException("stream getters are not supported");
    }

    @Override
    public Reader getCharacterStream(int columnIndex) throws SQLException {
        throw new SQLFeatureNotSupportedException("stream getters are not supported");
    }

    @Override
    public Reader getCharacterStream(String columnLabel) throws SQLException {
        throw new SQLFeatureNotSupportedException("stream getters are not supported");
    }

    @Override
    public Reader getNCharacterStream(int columnIndex) throws SQLException {
        throw new SQLFeatureNotSupportedException("stream getters are not supported");
    }

    @Override
    public Reader getNCharacterStream(String columnLabel) throws SQLException {
        throw new SQLFeatureNotSupportedException("stream getters are not supported");
    }

    @Override
    public String getNString(int columnIndex) throws SQLException {
        return getString(columnIndex);
    }

    @Override
    public String getNString(String columnLabel) throws SQLException {
        return getString(columnLabel);
    }

    @Override
    public Ref getRef(int columnIndex) throws SQLException {
        throw new SQLFeatureNotSupportedException("Ref is not supported");
    }

    @Override
    public Ref getRef(String columnLabel) throws SQLException {
        throw new SQLFeatureNotSupportedException("Ref is not supported");
    }

    @Override
    public Blob getBlob(int columnIndex) throws SQLException {
        throw new SQLFeatureNotSupportedException("Blob is not supported");
    }

    @Override
    public Blob getBlob(String columnLabel) throws SQLException {
        throw new SQLFeatureNotSupportedException("Blob is not supported");
    }

    @Override
    public Clob getClob(int columnIndex) throws SQLException {
        throw new SQLFeatureNotSupportedException("Clob is not supported");
    }

    @Override
    public Clob getClob(String columnLabel) throws SQLException {
        throw new SQLFeatureNotSupportedException("Clob is not supported");
    }

    @Override
    public NClob getNClob(int columnIndex) throws SQLException {
        throw new SQLFeatureNotSupportedException("NClob is not supported");
    }

    @Override
    public NClob getNClob(String columnLabel) throws SQLException {
        throw new SQLFeatureNotSupportedException("NClob is not supported");
    }

    @Override
    public Array getArray(int columnIndex) throws SQLException {
        throw new SQLFeatureNotSupportedException("Array is not supported");
    }

    @Override
    public Array getArray(String columnLabel) throws SQLException {
        throw new SQLFeatureNotSupportedException("Array is not supported");
    }

    @Override
    public URL getURL(int columnIndex) throws SQLException {
        throw new SQLFeatureNotSupportedException("URL is not supported");
    }

    @Override
    public URL getURL(String columnLabel) throws SQLException {
        throw new SQLFeatureNotSupportedException("URL is not supported");
    }

    @Override
    public RowId getRowId(int columnIndex) throws SQLException {
        throw new SQLFeatureNotSupportedException("RowId is not supported");
    }

    @Override
    @Deprecated
    public InputStream getUnicodeStream(int columnIndex) throws SQLException {
        throw new SQLFeatureNotSupportedException("stream getters are not supported");
    }

    @Override
    @Deprecated
    public InputStream getUnicodeStream(String columnLabel) throws SQLException {
        throw new SQLFeatureNotSupportedException("stream getters are not supported");
    }

    @Override
    public RowId getRowId(String columnLabel) throws SQLException {
        throw new SQLFeatureNotSupportedException("RowId is not supported");
    }

    @Override
    public SQLXML getSQLXML(int columnIndex) throws SQLException {
        throw new SQLFeatureNotSupportedException("SQLXML is not supported");
    }

    @Override
    public SQLXML getSQLXML(String columnLabel) throws SQLException {
        throw new SQLFeatureNotSupportedException("SQLXML is not supported");
    }

    @Override
    public <T> T getObject(int columnIndex, Class<T> type) throws SQLException {
        Object v = value(columnIndex);
        if (v == null) {
            return null;
        }
        return convertObject(v, type, columnIndex);
    }

    @Override
    public <T> T getObject(String columnLabel, Class<T> type) throws SQLException {
        return getObject(findColumn(columnLabel), type);
    }

    @SuppressWarnings("unchecked")
    private <T> T convertObject(Object v, Class<T> type, int columnIndex) throws SQLException {
        if (type == Object.class) {
            return (T) v;
        }
        if (type == String.class) {
            return (T) toText(v);
        }
        if (type == Long.class) {
            return (T) Long.valueOf(toLong(v));
        }
        if (type == Integer.class) {
            return (T) Integer.valueOf(toInt(v));
        }
        if (type == Double.class) {
            return (T) Double.valueOf(toDouble(v));
        }
        if (type == Float.class) {
            return (T) Float.valueOf((float) toDouble(v));
        }
        if (type == Boolean.class) {
            return (T) Boolean.valueOf(getBoolean(columnIndex));
        }
        if (type == Short.class) {
            return (T) Short.valueOf(toShort(v));
        }
        if (type == Byte.class) {
            return (T) Byte.valueOf(toByte(v));
        }
        if (type == BigDecimal.class) {
            return (T) getBigDecimal(columnIndex);
        }
        if (type == byte[].class) {
            return (T) getBytes(columnIndex);
        }
        if (java.util.Date.class.isAssignableFrom(type)) {
            java.util.Date d = toDate(v, Timestamp.class, 0);
            if (d == null) {
                return null;
            }
            if (type == Timestamp.class) {
                return (T) new Timestamp(d.getTime());
            }
            if (type == Date.class) {
                return (T) new Date(d.getTime());
            }
            if (type == Time.class) {
                return (T) new Time(d.getTime());
            }
        }
        if (type.isInstance(v)) {
            return (T) v;
        }
        throw new SQLException("cannot convert column " + columnIndex + " to " + type.getName());
    }

    // ==================== wrapper ====================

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
