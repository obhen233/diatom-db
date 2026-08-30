package com.github.obhen233.auth;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * P13 认证单元测试：PBKDF2 哈希/校验、错误密码拒绝、token 颁发/校验/过期。
 */
public class AuthenticatorTest {

    @Test
    public void testHashAndVerify() {
        Authenticator a = new Authenticator();
        String stored = a.hash("s3cret");
        assertTrue("correct password should verify", a.verify("s3cret", stored));
        assertFalse("wrong password should fail", a.verify("nope", stored));
        assertFalse("empty password should fail", a.verify("", stored));
    }

    @Test
    public void testHashSaltIsRandomPerCall() {
        Authenticator a = new Authenticator();
        assertNotEquals("same password hashed twice should differ (random salt)",
                a.hash("pw"), a.hash("pw"));
    }

    @Test
    public void testVerifyRejectsMalformedStub() {
        Authenticator a = new Authenticator();
        assertFalse(a.verify("pw", null));
        assertFalse(a.verify("pw", ""));
        assertFalse(a.verify("pw", "1:2:3:4"));
        assertFalse(a.verify("pw", "not-a-stub"));
    }

    @Test
    public void testTokenIssueAndVerify() {
        Authenticator a = new Authenticator();
        String token = a.issueToken("alice");
        assertTrue("issued token should verify", "alice".equals(a.verifyToken(token)));
        assertNull("garbage token should be rejected", a.verifyToken("garbage"));
        assertNull("null token should be rejected", a.verifyToken(null));
    }

    @Test
    public void testTokenExpires() {
        Authenticator a = new Authenticator();
        long[] now = {1_000_000L};
        a.setClock(() -> now[0]);
        String token = a.issueToken("bob");
        now[0] += 3600_000L; // 恰好在 TTL 内
        assertTrue("token valid within TTL", "bob".equals(a.verifyToken(token)));
        now[0] += 1L; // 超时 1ms
        assertNull("token expired after TTL", a.verifyToken(token));
        // 过期 token 再次查询返回 null（已清除）
        assertNull("expired token removed", a.verifyToken(token));
    }
}
