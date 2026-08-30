package com.github.obhen233.net;

import com.github.obhen233.engine.row.RowMvccEngine;
import com.github.obhen233.net.client.NetClient;
import com.github.obhen233.net.protocol.ResultPacket;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * P28 host 级网络权限端到端：网络层 Session 从对端地址捕获 host（127.0.0.1），
 * {@code CREATE USER 'user'@'host'} 后按主机模式匹配登录——匹配 host 放行、不匹配拒绝。
 */
public class NetworkHostPermissionTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private DatabaseServer server;
    private int port;

    @Before
    public void setUp() throws Exception {
        server = new DatabaseServer("127.0.0.1", 0, temp.newFolder("db").toPath(), RowMvccEngine.ENGINE_NAME);
        server.start();
        port = server.port();
    }

    @After
    public void tearDown() {
        server.close();
    }

    @Test
    public void testPeerHostMatching() throws Exception {
        try (NetClient c = NetClient.connect("127.0.0.1", port)) {
            // 引导：匿名建首用户（peer=127.0.0.1）→ 登录 root
            assertEquals(ResultPacket.Kind.OK, c.execute("CREATE USER 'root'@'127.0.0.1' PASSWORD 'p'").kind());
            assertEquals(ResultPacket.Kind.OK, c.execute("LOGIN 'root' PASSWORD 'p'").kind());
            // 精确：本机 127.0.0.1 匹配
            assertEquals(ResultPacket.Kind.OK, c.execute("CREATE USER 'carol'@'127.0.0.1' PASSWORD 'c'").kind());
            // 前缀：127.0.0.% 匹配本机
            assertEquals(ResultPacket.Kind.OK, c.execute("CREATE USER 'bob'@'127.0.0.%' PASSWORD 'b'").kind());
            // CIDR 不覆盖本机 → 拒绝
            assertEquals(ResultPacket.Kind.OK, c.execute("CREATE USER 'alice'@'10.0.0.0/8' PASSWORD 'a'").kind());
            assertEquals(ResultPacket.Kind.OK, c.execute("LOGOUT").kind());

            assertEquals(ResultPacket.Kind.OK, c.execute("LOGIN 'carol' PASSWORD 'c'").kind());
            assertEquals(ResultPacket.Kind.OK, c.execute("LOGOUT").kind());
            assertEquals(ResultPacket.Kind.OK, c.execute("LOGIN 'bob' PASSWORD 'b'").kind());
            assertEquals(ResultPacket.Kind.OK, c.execute("LOGOUT").kind());

            ResultPacket denied = c.execute("LOGIN 'alice' PASSWORD 'a'");
            assertEquals(ResultPacket.Kind.ERROR, denied.kind());
            assertTrue("denied: " + denied.errorMessage(), denied.errorMessage().contains("invalid user or password"));
        }
    }
}
