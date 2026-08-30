package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import com.github.obhen233.type.collation.Collation;
import com.github.obhen233.type.collation.Collations;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 第五轮修复（fixes-round-5-plan.md）正确性用例：#40 哈希键契约、#43 INT 越界、#44 VARCHAR(n) 长度。
 */
public class Round5FixTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private interface SqlCase {
        void run(Executor ex) throws Exception;
    }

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

    // ==================== #40 哈希键契约 ====================

    @Test
    public void testHashKeyEqualsImpliesEqualHash() {
        Collation ci = Collations.caseInsensitive(StandardCharsets.UTF_8);
        // 1-arg（binary）：数值化字符串与数值键同哈希
        assertTrue(Values.keyEquals("5", 5L));
        assertEquals(Values.keyHash("5"), Values.keyHash(5L));
        assertTrue(Values.keyEquals("5", 5.0));
        assertEquals(Values.keyHash("5"), Values.keyHash(5.0));
        // 3-arg（_ci）：混合 String/Number 同样同哈希（#40 修复点）
        assertTrue(Values.keyEquals("5", 5L, ci));
        assertEquals(Values.keyHash("5", ci), Values.keyHash(5L, ci));
        assertTrue(Values.keyEquals("5.5", 5.5, ci));
        assertEquals(Values.keyHash("5.5", ci), Values.keyHash(5.5, ci));
        // 纯字符串 _ci 一致性不回归
        assertTrue(Values.keyEquals("AB", "ab", ci));
        assertEquals(Values.keyHash("AB", ci), Values.keyHash("ab", ci));
        // 非数值字符串仍走 col 哈希
        assertEquals(ci.hashCode("abc"), Values.keyHash("abc", ci));
    }

    // ==================== #43 INT 越界 ====================

    @Test
    public void testIntOverflowRejected() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL PRIMARY KEY, n INT)");
            try {
                ex.execute("INSERT INTO t VALUES (1, 3000000000)");
                fail("expected integer out of range");
            } catch (SqlExecException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("integer out of range"));
            }
            // 点查越界常量：不报错、回退扫描、返回空
            QueryResult r = ex.execute("SELECT * FROM t WHERE n = 3000000000");
            assertEquals(0, r.rowCount());
        });
    }

    // ==================== #44 VARCHAR(n) 长度 ====================

    @Test
    public void testVarcharLengthEnforced() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL PRIMARY KEY, name VARCHAR(3))");
            ex.execute("INSERT INTO t VALUES (1, 'abc')"); // 恰好长度
            try {
                ex.execute("INSERT INTO t VALUES (2, 'abcd')");
                fail("expected value too long");
            } catch (SqlExecException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("too long"));
            }
            try {
                ex.execute("UPDATE t SET name = 'xyzzy' WHERE id = 1");
                fail("expected value too long");
            } catch (SqlExecException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("too long"));
            }
            // 未超限 UPDATE 成功
            ex.execute("UPDATE t SET name = 'xy' WHERE id = 1");
            QueryResult r = ex.execute("SELECT id, name FROM t ORDER BY id");
            assertEquals(1, r.rowCount());
            assertEquals("xy", r.value(0, 1));
        });
    }

    // ==================== 工具 ====================

    private static List<Object> col(QueryResult r, int c) {
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < r.rowCount(); i++) {
            out.add(r.value(i, c));
        }
        return out;
    }
}
