package com.github.obhen233.jdbc;

import org.junit.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.SQLException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * #26/#27：JDBC URL authority 解析——IPv6 方括号字面量 host/port 拆分。
 * hostOf/portOf 为私有静态方法，经反射验证纯解析逻辑（无需真实 IPv6 服务端）。
 */
public class DriverUrlTest {

    private static String host(String authority) throws Exception {
        return (String) invoke(priv("hostOf"), authority);
    }

    private static int port(String authority) throws Exception {
        return (Integer) invoke(priv("portOf"), authority);
    }

    private static Method priv(String name) throws NoSuchMethodException {
        Method m = DiatomDriver.class.getDeclaredMethod(name, String.class);
        m.setAccessible(true);
        return m;
    }

    private static Object invoke(Method m, String arg) throws Exception {
        try {
            return m.invoke(null, arg);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw e;
        }
    }

    @Test
    public void testIpv6BracketLiteral() throws Exception {
        assertEquals("::1", host("[::1]"));
        assertEquals(DiatomDriver.DEFAULT_PORT, port("[::1]"));
        assertEquals("fe80::1", host("[fe80::1]:9609"));
        assertEquals(9609, port("[fe80::1]:9609"));
        assertEquals("2001:db8::1", host("[2001:db8::1]:1234"));
        assertEquals(1234, port("[2001:db8::1]:1234"));
    }

    @Test
    public void testIpv4AndHostname() throws Exception {
        assertEquals("localhost", host("localhost:9609"));
        assertEquals(9609, port("localhost:9609"));
        assertEquals("127.0.0.1", host("127.0.0.1"));
        assertEquals(DiatomDriver.DEFAULT_PORT, port("127.0.0.1"));
        assertEquals("db.example.com", host("db.example.com"));
        assertEquals(DiatomDriver.DEFAULT_PORT, port("db.example.com"));
    }

    @Test
    public void testInvalidAuthority() throws Exception {
        try {
            port("localhost:notaport");
            fail("expected SQLException for invalid port");
        } catch (SQLException e) {
            assertEquals("invalid port in URL: notaport", e.getMessage());
        }
        try {
            port("[::1]x9609");
            fail("expected SQLException for malformed bracket authority");
        } catch (SQLException e) {
            assertTrue(e.getMessage().startsWith("invalid authority"));
        }
    }

    @Test
    public void testAcceptsUrl() throws Exception {
        DiatomDriver d = new DiatomDriver();
        assertTrue(d.acceptsURL("jdbc:diatom://[::1]:9609"));
        assertTrue(d.acceptsURL("jdbc:diatom:remote://[fe80::1]"));
        assertFalse(d.acceptsURL("jdbc:mysql://localhost:3306"));
    }
}
