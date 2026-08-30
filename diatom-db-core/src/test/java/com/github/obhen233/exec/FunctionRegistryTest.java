package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P31 MySQL 常用函数（FunctionRegistry）测试：经无 FROM 的 {@code SELECT fn(...)} 求值。
 * <p>
 * 覆盖：字符串（LENGTH/CONCAT/CONCAT_WS/SUBSTRING/TRIM/LPAD/RPAD/REPLACE/REVERSE/REPEAT/
 * LOCATE/LEFT/RIGHT/ASCII/CHAR）、数值（ABS/CEIL/FLOOR/ROUND/TRUNCATE/MOD/POWER/SQRT/RAND/
 * SIGN/GREATEST/LEAST）、日期时间（NOW/CURDATE/CURTIME/YEAR/MONTH/DAY/HOUR/MINUTE/SECOND/
 * DATEDIFF/DATE_FORMAT/STR_TO_DATE）、流程（IF/IFNULL/NULLIF/COALESCE）、未知函数报错。
 */
public class FunctionRegistryTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private StorageEngine engine;
    private Executor ex;

    @Before
    public void setUp() throws Exception {
        engine = RowMemoryEngine.factory().create();
        engine.open(EngineContext.of(temp.newFolder().toPath()));
        ex = new Executor(engine);
    }

    @After
    public void tearDown() throws Exception {
        engine.close();
    }

    private Object scalar(String sql) {
        QueryResult r = ex.execute(sql);
        assertEquals(1, r.rowCount());
        return r.value(0, 0);
    }

    // ==================== 字符串 ====================

    @Test
    public void testStringFunctions() {
        assertEquals(3L, scalar("SELECT LENGTH('abc')"));
        assertEquals(2L, scalar("SELECT CHAR_LENGTH('你好')"));
        assertEquals("a-b-c", scalar("SELECT CONCAT_WS('-', 'a', 'b', 'c')"));
        assertEquals("a-c", scalar("SELECT CONCAT_WS('-', 'a', NULL, 'c')"));
        assertEquals("ell", scalar("SELECT SUBSTRING('hello', 2, 3)"));
        assertEquals("llo", scalar("SELECT SUBSTRING('hello', -3)"));
        assertEquals("hi", scalar("SELECT TRIM('  hi  ')"));
        assertEquals("hi  ", scalar("SELECT LTRIM('  hi  ')"));
        assertEquals("  hi", scalar("SELECT RTRIM('  hi  ')"));
        assertEquals("007", scalar("SELECT LPAD('7', 3, '0')"));
        assertEquals("700", scalar("SELECT RPAD('7', 3, '0')"));
        assertEquals("axax", scalar("SELECT REPLACE('abcabc', 'bc', 'x')"));
        assertEquals("cba", scalar("SELECT REVERSE('abc')"));
        assertEquals("ababab", scalar("SELECT REPEAT('ab', 3)"));
        assertEquals(2L, scalar("SELECT LOCATE('b', 'abc')"));
        assertEquals(0L, scalar("SELECT LOCATE('z', 'abc')"));
        assertEquals("he", scalar("SELECT LEFT('hello', 2)"));
        assertEquals("lo", scalar("SELECT RIGHT('hello', 2)"));
        assertEquals(65L, scalar("SELECT ASCII('A')"));
        assertEquals("Hi", scalar("SELECT CHAR(72, 105)"));
    }

    @Test
    public void testConcatNullPropagates() {
        assertNull(scalar("SELECT CONCAT('a', NULL, 'b')"));
    }

    // ==================== 数值 ====================

    @Test
    public void testNumericFunctions() {
        assertEquals(2L, scalar("SELECT CEIL(1.2)"));
        assertEquals(1L, scalar("SELECT FLOOR(1.8)"));
        assertEquals(2.0, (Double) scalar("SELECT ROUND(1.5)"), 0.0001);
        assertEquals(2L, scalar("SELECT ROUND(2)"));
        assertEquals(2L, scalar("SELECT ABS(-2)"));
        assertEquals(1L, scalar("SELECT MOD(10, 3)"));
        assertNull(scalar("SELECT MOD(10, 0)"));
        assertEquals(1024.0, (Double) scalar("SELECT POWER(2, 10)"), 0.0001);
        assertEquals(3.0, (Double) scalar("SELECT SQRT(9)"), 0.0001);
        assertNull(scalar("SELECT SQRT(-1)"));
        assertEquals(-1L, scalar("SELECT SIGN(-5)"));
        assertEquals(0L, scalar("SELECT SIGN(0)"));
        assertEquals(5L, scalar("SELECT GREATEST(1, 5, 3)"));
        assertEquals(1L, scalar("SELECT LEAST(1, 5, 3)"));
        assertEquals(1.2, (Double) scalar("SELECT TRUNCATE(1.239, 1)"), 0.0001);
    }

    @Test
    public void testRandDeterministicSeed() {
        double a = (Double) scalar("SELECT RAND(42)");
        double b = (Double) scalar("SELECT RAND(42)");
        assertEquals(a, b, 0.0);
        assertTrue(a >= 0.0 && a < 1.0);
    }

    // ==================== 日期时间 ====================

    @Test
    public void testDatePartFunctions() {
        assertEquals(2024L, scalar("SELECT YEAR('2024-03-15 10:20:30')"));
        assertEquals(3L, scalar("SELECT MONTH('2024-03-15')"));
        assertEquals(15L, scalar("SELECT DAY('2024-03-15')"));
        assertEquals(10L, scalar("SELECT HOUR('2024-03-15 10:20:30')"));
        assertEquals(20L, scalar("SELECT MINUTE('2024-03-15 10:20:30')"));
        assertEquals(30L, scalar("SELECT SECOND('2024-03-15 10:20:30')"));
        assertEquals(5L, scalar("SELECT DATEDIFF('2024-03-20', '2024-03-15')"));
    }

    @Test
    public void testDateFormatStrToDate() {
        assertEquals("2024-03-05", scalar("SELECT DATE_FORMAT('2024-03-05', '%Y-%m-%d')"));
        assertEquals("2024-03-05 00:00:00", scalar("SELECT STR_TO_DATE('2024-03-05', '%Y-%m-%d')"));
        assertEquals("2024-03-05 13:14:15", scalar("SELECT STR_TO_DATE('2024-03-05 13:14:15', '%Y-%m-%d %H:%i:%s')"));
    }

    @Test
    public void testCurrentDateTime() {
        String now = (String) scalar("SELECT NOW()");
        assertTrue(now.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"));
        String today = (String) scalar("SELECT CURDATE()");
        assertTrue(today.matches("\\d{4}-\\d{2}-\\d{2}"));
        String now2 = (String) scalar("SELECT CURTIME()");
        assertTrue(now2.matches("\\d{2}:\\d{2}:\\d{2}"));
    }

    // ==================== 流程 / 逻辑 ====================

    @Test
    public void testFlowFunctions() {
        assertEquals("b", scalar("SELECT IF(1 > 2, 'a', 'b')"));
        assertEquals("x", scalar("SELECT IFNULL(NULL, 'x')"));
        assertEquals("y", scalar("SELECT IFNULL('y', 'x')"));
        assertNull(scalar("SELECT NULLIF(1, 1)"));
        assertEquals(1L, scalar("SELECT NULLIF(1, 2)"));
        assertEquals("z", scalar("SELECT COALESCE(NULL, NULL, 'z')"));
    }

    @Test
    public void testUnknownFunctionError() {
        try {
            ex.execute("SELECT FOO(1)");
            fail("expected SqlExecException");
        } catch (SqlExecException e) {
            assertTrue(e.getMessage().contains("unknown function"));
            // B17：错误码区分「函数不存在」（P29 程序化识别）
            assertEquals(2006, e.getErrorCode());
        }
    }
}
