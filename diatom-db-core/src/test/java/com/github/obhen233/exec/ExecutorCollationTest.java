package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P14 字符集与排序规则端到端测试：对 row_mem 与 row_disk 两个引擎运行同一套 SQL 用例。
 * <p>
 * 覆盖：VARCHAR(n) CHARACTER SET gbk 编解码往返、GBK 严格模式不可表示字符报错、
 * 表级 DEFAULT CHARSET/COLLATE、_ci collation 下 WHERE 等值 / ORDER BY / DISTINCT / LIKE、
 * locale_zh-CN 中文排序、CONVERT(... USING ...) / CAST(... CHARACTER SET ...)。
 */
public class ExecutorCollationTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private interface SqlCase {
        void run(Executor ex) throws Exception;
    }

    /** 对两个引擎各跑一遍用例（每个引擎独立临时目录）。 */
    private void both(SqlCase body) throws Exception {
        for (boolean disk : new boolean[]{false, true}) {
            StorageEngine e = disk ? RowDiskEngine.factory().create() : RowMemoryEngine.factory().create();
            try {
                e.open(EngineContext.of(temp.newFolder().toPath()));
                body.run(new Executor(e));
            } finally {
                e.close();
            }
        }
    }

    /** 收集第 c 列（0 起始）的全部值。 */
    private static List<Object> col(QueryResult r, int c) {
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < r.rowCount(); i++) {
            out.add(r.value(i, c));
        }
        return out;
    }

    /** 期望执行抛错（编码失败 / 语法不支持等）。 */
    private static void expectError(Executor ex, String sql, String msgPart) {
        try {
            ex.execute(sql);
            fail("expected error for: " + sql);
        } catch (RuntimeException e) {
            if (msgPart != null) {
                assertTrue("message should contain '" + msgPart + "': " + e.getMessage(),
                        e.getMessage().contains(msgPart));
            }
        }
    }

    // ==================== 列级字符集 ====================

    @Test
    public void testColumnCharsetGbkRoundTrip() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(50) CHARACTER SET gbk, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t VALUES (1, '中文')");
            QueryResult r = ex.execute("SELECT name FROM t");
            assertEquals("中文", r.value(0, 0));
            assertEquals("中文", ex.execute("SELECT name FROM t WHERE id = 1").value(0, 0));
        });
    }

    @Test
    public void testColumnCharsetGbkStrictError() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(50) CHARACTER SET gbk, PRIMARY KEY (id))");
            // U+1F600（emoji）不在 GBK 字符集内 → 严格模式编码失败
            expectError(ex, "INSERT INTO t VALUES (1, '\uD83D\uDE00')", "encoded");
        });
    }

    @Test
    public void testGbkAsciiRepresentable() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(50) CHARACTER SET gbk, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t VALUES (1, 'Hello \u4E2D\u6587 123')");
            assertEquals("Hello \u4E2D\u6587 123",
                    ex.execute("SELECT name FROM t").value(0, 0));
        });
    }

    @Test
    public void testTableLevelDefaultCharsetCollate() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(50), PRIMARY KEY (id))"
                    + " DEFAULT CHARSET=gbk COLLATE=gbk_chinese_ci");
            ex.execute("INSERT INTO t VALUES (1, '中文')");
            QueryResult r = ex.execute("SELECT name FROM t WHERE name = '中文'");
            assertEquals("中文", r.value(0, 0));
        });
    }

    // ==================== _ci 排序规则 ====================

    @Test
    public void testWhereCiEquals() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(100)"
                    + " CHARACTER SET utf8 COLLATE utf8_general_ci, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t VALUES (1, 'alice'), (2, 'bob')");
            QueryResult r = ex.execute("SELECT id FROM t WHERE name = 'ALICE'");
            assertEquals(1, r.rowCount());
            assertEquals(1L, r.value(0, 0));
        });
    }

    @Test
    public void testOrderByCiIgnoresCase() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(100)"
                    + " CHARACTER SET utf8 COLLATE utf8_general_ci, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t VALUES (1, 'alice'), (2, 'BOB'), (3, 'Carol'), (4, 'dave')");
            QueryResult r = ex.execute("SELECT name FROM t ORDER BY name");
            // 折叠大写序：ALICE < BOB < CAROL < DAVE → 原文序 alice, BOB, Carol, dave
            assertEquals(Arrays.asList("alice", "BOB", "Carol", "dave"), col(r, 0));
        });
    }

    @Test
    public void testDistinctCi() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(100)"
                    + " CHARACTER SET utf8 COLLATE utf8_general_ci, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t VALUES (1, 'Alice'), (2, 'alice'), (3, 'BOB')");
            QueryResult r = ex.execute("SELECT DISTINCT name FROM t");
            assertEquals(2, r.rowCount());
        });
    }

    @Test
    public void testLikeCi() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(100)"
                    + " CHARACTER SET utf8 COLLATE utf8_general_ci, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t VALUES (1, 'Alice'), (2, 'bob')");
            QueryResult r = ex.execute("SELECT id FROM t WHERE name LIKE 'A%'");
            assertEquals(1, r.rowCount());
            assertEquals(1L, r.value(0, 0));
        });
    }

    // ==================== locale 排序 ====================

    @Test
    public void testOrderByLocaleZh() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, word VARCHAR(100)"
                    + " CHARACTER SET utf8 COLLATE locale_zh-CN, PRIMARY KEY (id))");
            // 安(an) < 波(bo) < 陈(chen)：拼音序
            ex.execute("INSERT INTO t VALUES (1, '陈'), (2, '安'), (3, '波')");
            QueryResult r = ex.execute("SELECT word FROM t ORDER BY word");
            assertEquals(Arrays.asList("安", "波", "陈"), col(r, 0));
        });
    }

    // ==================== CONVERT / CAST ====================

    @Test
    public void testConvertUsing() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(100), PRIMARY KEY (id))");
            ex.execute("INSERT INTO t VALUES (1, '中文')");
            QueryResult r = ex.execute("SELECT CONVERT(name USING gbk) FROM t");
            assertEquals("中文", r.value(0, 0));
        });
    }

    @Test
    public void testCastVarcharCharset() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(100), PRIMARY KEY (id))");
            ex.execute("INSERT INTO t VALUES (1, 'abc')");
            QueryResult r = ex.execute("SELECT CAST(name AS VARCHAR(20) CHARACTER SET gbk) FROM t");
            assertEquals("abc", r.value(0, 0));
        });
    }

    // B16：VARBINARY 列 → CAST AS VARCHAR 按目标字符集解码（旧代码 String.valueOf(byte[])
    // 输出 "[B@..." 垃圾；CAST('hello' AS VARBINARY) 产生 UTF-8 字节，解码后还原 "hello"）
    @Test
    public void testCastVarbinaryToVarchar() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, b VARBINARY, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t VALUES (1, CAST('hello' AS VARBINARY))");
            QueryResult r = ex.execute("SELECT CAST(b AS VARCHAR) FROM t");
            assertEquals("hello", r.value(0, 0));
            // 目标字符集显式指定 GBK 也能解码（ASCII 字节在 GBK 下同形）
            r = ex.execute("SELECT CAST(b AS VARCHAR CHARACTER SET gbk) FROM t");
            assertEquals("hello", r.value(0, 0));
        });
    }
}
