package com.github.obhen233.auth;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 认证（P13）：PBKDF2 密码哈希/校验 + Web 会话 token 颁发与校验（带过期）。
 * <p>
 * 密码存根格式 {@code iterations:saltBase64:hashBase64}（PBKDF2WithHmacSHA256）。
 * token 为 SecureRandom 32 字节；会话默认 TTL 1 小时，过期即失效。时钟经 {@link #setClock}
 * 注入（测试可控会话超时）。
 */
public final class Authenticator {

    private static final String ALGO = "PBKDF2WithHmacSHA256";
    private static final int ITERATIONS = 10000;
    private static final int KEY_BITS = 256;
    private static final int SALT_BYTES = 16;
    private static final long SESSION_TTL_MS = 3600_000L;

    private final SecureRandom random = new SecureRandom();
    private final Map<String, TokenSession> tokens = new ConcurrentHashMap<>();
    private volatile LongSupplier clock = System::currentTimeMillis;

    /** 测试钩子：注入时钟（会话过期判定）。 */
    public void setClock(LongSupplier clock) {
        this.clock = clock != null ? clock : System::currentTimeMillis;
    }

    /** PBKDF2 哈希密码，返回存根 {@code iterations:salt:hash}。 */
    public String hash(String password) {
        byte[] salt = new byte[SALT_BYTES];
        random.nextBytes(salt);
        byte[] hash = pbkdf2(password.toCharArray(), salt, ITERATIONS, KEY_BITS);
        return ITERATIONS + ":" + Base64.getEncoder().encodeToString(salt)
                + ":" + Base64.getEncoder().encodeToString(hash);
    }

    /** 校验密码与存根是否匹配；存根格式非法返回 false。 */
    public boolean verify(String password, String stored) {
        if (password == null || stored == null) {
            return false;
        }
        try {
            String[] parts = stored.split(":");
            if (parts.length != 3) {
                return false;
            }
            int iterations = Integer.parseInt(parts[0]);
            byte[] salt = Base64.getDecoder().decode(parts[1]);
            byte[] expected = Base64.getDecoder().decode(parts[2]);
            byte[] actual = pbkdf2(password.toCharArray(), salt, iterations, expected.length * 8);
            return MessageDigest.isEqual(actual, expected);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 为用户颁发会话 token（Web 无状态入口用）。 */
    public String issueToken(String userName) {
        byte[] b = new byte[32];
        random.nextBytes(b);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        tokens.put(token, new TokenSession(userName, clock.getAsLong() + SESSION_TTL_MS));
        return token;
    }

    /** 校验 token，返回所属用户名；无效或过期返回 null（过期 token 即时清除）。 */
    public String verifyToken(String token) {
        if (token == null) {
            return null;
        }
        TokenSession ts = tokens.get(token);
        if (ts == null) {
            return null;
        }
        if (clock.getAsLong() > ts.expiresAt) {
            tokens.remove(token);
            return null;
        }
        return ts.userName;
    }

    private byte[] pbkdf2(char[] password, byte[] salt, int iterations, int bits) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, bits);
            SecretKeyFactory f = SecretKeyFactory.getInstance(ALGO);
            return f.generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("PBKDF2 " + ALGO + " unavailable: " + e.getMessage(), e);
        }
    }

    private static final class TokenSession {
        final String userName;
        final long expiresAt;

        TokenSession(String userName, long expiresAt) {
            this.userName = userName;
            this.expiresAt = expiresAt;
        }
    }
}
