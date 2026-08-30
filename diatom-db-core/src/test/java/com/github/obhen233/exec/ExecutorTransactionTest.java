package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import com.github.obhen233.engine.row.RowMvccEngine;
import com.github.obhen233.sql.Parser;
import com.github.obhen233.sql.ast.TransactionStmt;
import com.github.obhen233.txn.IsolationLevel;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P9 执行器事务集成测试：BEGIN/INSERT/COMMIT、ROLLBACK、跨事务持久、无事务 COMMIT 报错、
 * 非事务引擎报错、默认 RR 隔离、解析层 TransactionStmt。
 */
public class ExecutorTransactionTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static RowMvccEngine openMvcc(Path dir) throws Exception {
        RowMvccEngine e = (RowMvccEngine) RowMvccEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    private static void seedUsers(Executor ex) {
        ex.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR NOT NULL, age INT, PRIMARY KEY (id))");
        ex.execute("INSERT INTO users VALUES (1, 'Alice', 30)");
    }

    private static void expectSqlError(Executor ex, String sql, String msgPart) {
        try {
            ex.execute(sql);
            fail("expected SqlExecException for: " + sql);
        } catch (SqlExecException e) {
            if (msgPart != null) {
                assertTrue("message should contain '" + msgPart + "': " + e.getMessage(),
                        e.getMessage().contains(msgPart));
            }
        }
    }

    @Test
    public void testBeginInsertCommit() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("commit").toPath());
        try {
            Executor ex = new Executor(e);
            seedUsers(ex);
            ex.execute("BEGIN");
            ex.execute("INSERT INTO users VALUES (2, 'Bob', 25)");
            ex.execute("COMMIT");
            QueryResult r = ex.execute("SELECT id, name FROM users ORDER BY id");
            assertEquals(2, r.rowCount());
            assertEquals(2L, r.value(1, 0));
            assertEquals("Bob", r.value(1, 1));
        } finally {
            e.close();
        }
    }

    @Test
    public void testBeginInsertRollback() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("rollback").toPath());
        try {
            Executor ex = new Executor(e);
            seedUsers(ex);
            ex.execute("BEGIN");
            ex.execute("INSERT INTO users VALUES (2, 'Bob', 25)");
            ex.execute("UPDATE users SET name = 'X' WHERE id = 1");
            ex.execute("ROLLBACK");
            // 回滚后：2 号行不存在，1 号行恢复原值
            QueryResult r = ex.execute("SELECT id, name FROM users ORDER BY id");
            assertEquals(1, r.rowCount());
            assertEquals("Alice", r.value(0, 1));
        } finally {
            e.close();
        }
    }

    @Test
    public void testCommittedPersistsAcrossTransactions() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("persist").toPath());
        try {
            Executor ex = new Executor(e);
            seedUsers(ex);
            ex.execute("BEGIN");
            ex.execute("INSERT INTO users VALUES (2, 'Bob', 25)");
            ex.execute("COMMIT");
            // 新事务（隐式/显式）都能看到已提交行
            ex.execute("BEGIN");
            QueryResult r = ex.execute("SELECT id FROM users WHERE id = 2");
            assertEquals(1, r.rowCount());
            ex.execute("ROLLBACK");
            // 回滚不影响已提交数据
            assertEquals(2L, ex.execute("SELECT COUNT(*) FROM users").value(0, 0));
        } finally {
            e.close();
        }
    }

    @Test
    public void testCommitWithoutBeginErrors() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("nobegin").toPath());
        try {
            Executor ex = new Executor(e);
            seedUsers(ex);
            expectSqlError(ex, "COMMIT", "no active transaction");
            expectSqlError(ex, "ROLLBACK", "no active transaction");
        } finally {
            e.close();
        }
    }

    @Test
    public void testTransactionOnRowMemErrors() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder("rowmem").toPath()));
        try {
            Executor ex = new Executor(e);
            expectSqlError(ex, "BEGIN", "transactional engine");
            expectSqlError(ex, "COMMIT", "transactional engine");
        } finally {
            e.close();
        }
    }

    @Test
    public void testDefaultIsolationIsRR() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("default").toPath());
        try {
            assertEquals("默认隔离级别应为 REPEATABLE_READ", IsolationLevel.REPEATABLE_READ, e.isolationLevel());
            Executor ex = new Executor(e);
            seedUsers(ex);
            ex.execute("BEGIN");
            ex.execute("INSERT INTO users VALUES (3, 'Carol', 35)");
            ex.execute("COMMIT");
            assertEquals(2L, ex.execute("SELECT COUNT(*) FROM users").value(0, 0));
        } finally {
            e.close();
        }
    }

    @Test
    public void testParserProducesTransactionStmt() {
        TransactionStmt b = (TransactionStmt) Parser.parse("BEGIN");
        assertEquals(TransactionStmt.Action.BEGIN, b.action());
        TransactionStmt c = (TransactionStmt) Parser.parse("COMMIT");
        assertEquals(TransactionStmt.Action.COMMIT, c.action());
        TransactionStmt r = (TransactionStmt) Parser.parse("ROLLBACK");
        assertEquals(TransactionStmt.Action.ROLLBACK, r.action());
        assertEquals("BEGIN", b.toString());
        // 小写亦可解析
        assertEquals(TransactionStmt.Action.COMMIT, ((TransactionStmt) Parser.parse("commit")).action());
    }

    @Test
    public void testRollbackInsideTransactionKeepsCommittedRows() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("mix").toPath());
        try {
            Executor ex = new Executor(e);
            seedUsers(ex);
            // 已提交的 Alice 保留；事务内插入 Bob 回滚
            ex.execute("BEGIN");
            ex.execute("INSERT INTO users VALUES (2, 'Bob', 25)");
            ex.execute("ROLLBACK");
            assertEquals("Bob 应被回滚", 0, ex.execute("SELECT id FROM users WHERE id = 2").rowCount());
            // Alice 仍在
            assertEquals(1L, ex.execute("SELECT COUNT(*) FROM users").value(0, 0));
        } finally {
            e.close();
        }
    }

    @Test
    public void testDuplicateInsertInTransactionRejected() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("dup-txn").toPath());
        try {
            Executor ex = new Executor(e);
            seedUsers(ex);
            ex.execute("BEGIN");
            // 同一事务内未提交的重复主键 INSERT → 必须报错（即使行 2 尚未提交）
            ex.execute("INSERT INTO users VALUES (2, 'Bob', 25)");
            try {
                ex.execute("INSERT INTO users VALUES (2, 'Dup', 99)");
                fail("same-txn duplicate insert should throw");
            } catch (RuntimeException dup) {
                assertTrue("msg should contain 'duplicate': " + dup.getMessage(),
                        dup.getMessage().contains("duplicate"));
            }
            // 已提交行的重复插入也应报错
            try {
                ex.execute("INSERT INTO users VALUES (1, 'Dup', 99)");
                fail("duplicate insert of committed row should throw");
            } catch (RuntimeException dup) {
                assertTrue(dup.getMessage().contains("duplicate"));
            }
            ex.execute("ROLLBACK");
            assertEquals(1L, ex.execute("SELECT COUNT(*) FROM users").value(0, 0)); // Alice 保留
        } finally {
            e.close();
        }
    }

    @Test
    public void testMultiRowInsertAtomicOnDuplicate() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("dup-atomic").toPath());
        try {
            Executor ex = new Executor(e);
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            // 多行 INSERT 含重复主键：整条语句回滚（语句级原子），一条都不留
            try {
                ex.execute("INSERT INTO t VALUES (1), (2), (2)");
                fail("multi-row duplicate should throw");
            } catch (RuntimeException dup) {
                assertTrue(dup.getMessage().contains("duplicate"));
            }
            assertEquals(0L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
        } finally {
            e.close();
        }
    }

    // #25 B3：显式事务内多行 DML 语句级回滚——失败语句自己的改动撤销，事务保持活动
    @Test
    public void testMultiRowInsertAtomicInExplicitTxn() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("stmt-rollback").toPath());
        try {
            Executor ex = new Executor(e);
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR, PRIMARY KEY (id))");
            ex.execute("BEGIN");
            try {
                ex.execute("INSERT INTO t VALUES (1, 'a'), (2, 'b'), (2, 'dup')");
                fail("multi-row duplicate should throw");
            } catch (RuntimeException dup) {
                assertTrue(dup.getMessage().contains("duplicate"));
            }
            // 语句失败后：前两行也被撤销（语句级原子），事务仍活动
            assertEquals("failed statement must roll back its own rows",
                    0L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
            // 事务仍可用：后续语句成功，再提交
            ex.execute("INSERT INTO t VALUES (1, 'a')");
            ex.execute("COMMIT");
            assertEquals(1L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
            assertEquals("a", ex.execute("SELECT name FROM t WHERE id = 1").value(0, 0));
        } finally {
            e.close();
        }
    }

    // #25 B3：显式事务内语句回滚不影响先前语句的改动（写集只剔除被撤销的键）
    @Test
    public void testStatementRollbackKeepsEarlierWrites() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("stmt-keep").toPath());
        try {
            Executor ex = new Executor(e);
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR, PRIMARY KEY (id))");
            ex.execute("BEGIN");
            ex.execute("INSERT INTO t VALUES (1, 'a')"); // 本语句成功，写集 {t,1}
            try {
                ex.execute("INSERT INTO t VALUES (1, 'dup'), (3, 'c')"); // 首行撞 1 → 本语句无写
                fail("duplicate should throw");
            } catch (RuntimeException dup) {
                // expected
            }
            // 语句失败但先前成功语句的写仍保留（1 仍在，且未被误删）
            assertEquals(1L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
            assertEquals("a", ex.execute("SELECT name FROM t WHERE id = 1").value(0, 0));
            // 后续语句成功 → 提交后写集全部生效（3 也来自后续语句）
            ex.execute("INSERT INTO t VALUES (3, 'c')");
            ex.execute("COMMIT");
            assertEquals(2L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
        } finally {
            e.close();
        }
    }
}
