package com.github.obhen233.shell;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.row.RowMvccEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 进程内 Shell 测试：引擎内嵌直连（不经网络）执行 SQL。
 * <p>
 * 覆盖：CRUD 往返、查询表格渲染、错误文本（坏 SQL/缺表）、进程内事务
 * （BEGIN/INSERT/COUNT/ROLLBACK）、退出命令不当作 SQL。
 */
public class ShellTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private Shell openShell() throws Exception {
        return new Shell(newRowMvcc());
    }

    private RowMvccEngine newRowMvcc() throws Exception {
        RowMvccEngine e = (RowMvccEngine) RowMvccEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        return e;
    }

    @Test
    public void testShellCrud() throws Exception {
        try (Shell sh = openShell()) {
            String create = sh.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR NOT NULL, PRIMARY KEY (id))");
            assertTrue("create 应返回 OK 消息: " + create, create.contains("CREATE TABLE"));

            assertTrue(sh.execute("INSERT INTO users VALUES (1, 'Alice'), (2, 'Bob')").contains("2 row(s)"));

            String sel = sh.execute("SELECT id, name FROM users ORDER BY id");
            assertTrue("查询应含 Alice: " + sel, sel.contains("Alice"));
            assertTrue("查询应含 Bob: " + sel, sel.contains("Bob"));

            assertTrue(sh.execute("UPDATE users SET name = 'A2' WHERE id = 1").contains("1 row(s)"));
            assertTrue(sh.execute("SELECT name FROM users WHERE id = 1").contains("A2"));

            assertTrue(sh.execute("DELETE FROM users WHERE id = 2").contains("1 row(s)"));
            String after = sh.execute("SELECT COUNT(*) FROM users");
            assertTrue("删除后应剩 1 行: " + after, after.contains("1"));
        }
    }

    @Test
    public void testShellErrors() throws Exception {
        try (Shell sh = openShell()) {
            sh.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR NOT NULL, PRIMARY KEY (id))");
            String bad = sh.execute("SELECT FROM");
            assertTrue("坏 SQL 应返回 ERROR: " + bad, bad.startsWith("ERROR"));
            assertTrue("解析错误应含行列号: " + bad, bad.contains("line"));
            assertTrue("缺表应返回 ERROR", sh.execute("SELECT * FROM nope").startsWith("ERROR"));
        }
    }

    @Test
    public void testShellTransactionInProcess() throws Exception {
        try (Shell sh = openShell()) {
            sh.execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
            sh.execute("INSERT INTO t VALUES (1, 'seed')");

            assertTrue(sh.execute("BEGIN").contains("BEGIN"));
            sh.execute("INSERT INTO t VALUES (2, 'in-tx')");
            // 进程内 read-your-writes
            assertTrue("事务内可见未提交行: " + sh.execute("SELECT COUNT(*) FROM t"),
                    sh.execute("SELECT COUNT(*) FROM t").contains("2"));
            assertTrue(sh.execute("ROLLBACK").contains("ROLLBACK"));
            // 回滚后只剩 1
            assertTrue("回滚后应剩 1: " + sh.execute("SELECT COUNT(*) FROM t"),
                    sh.execute("SELECT COUNT(*) FROM t").contains("1"));

            // 提交事务
            assertTrue(sh.execute("BEGIN").contains("BEGIN"));
            sh.execute("INSERT INTO t VALUES (3, 'committed')");
            assertTrue(sh.execute("COMMIT").contains("COMMIT"));
            assertTrue("提交后应剩 2: " + sh.execute("SELECT COUNT(*) FROM t"),
                    sh.execute("SELECT COUNT(*) FROM t").contains("2"));
        }
    }

    @Test
    public void testExitCommandIsNotSql() throws Exception {
        // exit/quit 是 REPL 循环拦截的交互命令（isExitCommand），不经 execute() 走 SQL 解析
        assertTrue("exit 应是退出命令", Shell.isExitCommand("exit"));
        assertTrue("EXIT 大小写不敏感", Shell.isExitCommand("EXIT"));
        assertTrue("quit 应是退出命令", Shell.isExitCommand("quit"));
        assertTrue("quit 带空格应识别", Shell.isExitCommand("  quit  "));
        assertFalse("普通 SQL 不是退出命令", Shell.isExitCommand("SELECT 1"));
        assertFalse("含 SQL 前缀不算退出命令", Shell.isExitCommand("exit;"));
        assertFalse("非命令不算退出", Shell.isExitCommand("help"));
    }
}
