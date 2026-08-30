package com.github.obhen233.exec;

import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.collation.Collation;
import com.github.obhen233.type.collation.Collations;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * P2 LIKE 常量 pattern 快速路径测试：{@code likeMatch} 对简单 pattern（无通配/前导
 * {@code %}/尾随 {@code %}/双侧 {@code %}）走 equals/startsWith/endsWith/contains，
 * 须与参考动态规划（同 charEquals 语义）在输入矩阵上逐对等价；复杂 pattern
 * （含 {@code _}、内部多个 {@code %}）仍走 DP 且结果一致。
 */
public class ExprEvaluatorLikeTest {

    private static final Collation BIN = Collations.binary(CharsetCodec.DEFAULT_CHARSET);
    private static final Collation CI = Collations.caseInsensitive(CharsetCodec.DEFAULT_CHARSET);

    /** 参考 LIKE 动态规划（无 memo，等价于 ExprEvaluator 内部 DP 的匹配语义）。 */
    private static boolean refLike(String s, String p, Collation col) {
        return ref(s, 0, p, 0, col);
    }

    private static boolean ref(String s, int si, String p, int pi, Collation col) {
        if (pi == p.length()) {
            return si == s.length();
        }
        char pc = p.charAt(pi);
        if (pc == '%') {
            return ref(s, si, p, pi + 1, col) || (si < s.length() && ref(s, si + 1, p, pi, col));
        }
        if (pc == '_') {
            return si < s.length() && ref(s, si + 1, p, pi + 1, col);
        }
        return si < s.length() && col.charEquals(pc, s.charAt(si))
                && ref(s, si + 1, p, pi + 1, col);
    }

    /** 快速路径（或 DP）须与参考实现逐对一致：覆盖简单/复杂 pattern + 二/不区分大小写 collation。 */
    @Test
    public void testFastPathsEquivalentToReference() {
        String[] ss = {"", "a", "ab", "abc", "abcde", "xyzabc", "abcxyz", "aXb",
                "Alice", "alice", "ALICE", "_", "%", "hello", "he", "ell", "lo", "heXlo"};
        String[] ps = {"", "%", "%%", "%%%", "a", "%a", "a%", "%a%", "ab", "%ab", "ab%",
                "%ab%", "a%b", "a%bc", "%a%b", "a_b", "_a", "a_", "%_%", "%a_%", "a%c",
                "abc%def", "%abc", "abc%", "%abc%", "%%abc%%", "a%%b", "%%a", "a%%",
                "h%o", "h_llo", "he%lo", "hello", "%hello", "hello%", "%hello%", "_", "%_"};
        for (String s : ss) {
            for (String p : ps) {
                for (Collation col : new Collation[]{BIN, CI}) {
                    boolean exp = refLike(s, p, col);
                    assertEquals("likeMatch(" + s + ", " + p + ", " + col.name() + ")",
                            exp, ExprEvaluator.likeMatch(s, p, col));
                }
            }
        }
    }

    // ==================== 二进制 collation 快速路径形状 ====================

    @Test
    public void testNoWildcardEquals() {
        assertTrue(ExprEvaluator.likeMatch("hello", "hello", BIN));
        assertFalse(ExprEvaluator.likeMatch("hello", "hell", BIN));
        assertFalse(ExprEvaluator.likeMatch("hello", "helloo", BIN));
        assertTrue(ExprEvaluator.likeMatch("", "", BIN));
    }

    @Test
    public void testContains() {
        assertTrue(ExprEvaluator.likeMatch("hello", "%ell%", BIN));
        assertTrue(ExprEvaluator.likeMatch("hello", "%lo%", BIN));
        assertFalse(ExprEvaluator.likeMatch("hello", "%xyz%", BIN));
        assertTrue(ExprEvaluator.likeMatch("hello", "%%ell%%", BIN)); // 折叠多余 %
    }

    @Test
    public void testStartsWith() {
        assertTrue(ExprEvaluator.likeMatch("hello", "he%", BIN));
        assertTrue(ExprEvaluator.likeMatch("hello", "hello%", BIN));
        assertFalse(ExprEvaluator.likeMatch("hello", "he", BIN));
        assertFalse(ExprEvaluator.likeMatch("hello", "hellx%", BIN));
    }

    @Test
    public void testEndsWith() {
        assertTrue(ExprEvaluator.likeMatch("hello", "%llo", BIN));
        assertTrue(ExprEvaluator.likeMatch("hello", "%hello", BIN));
        assertFalse(ExprEvaluator.likeMatch("hello", "%he", BIN));
    }

    @Test
    public void testAllWildcards() {
        assertTrue(ExprEvaluator.likeMatch("", "%", BIN));
        assertTrue(ExprEvaluator.likeMatch("anything", "%", BIN));
        assertTrue(ExprEvaluator.likeMatch("anything", "%%%", BIN));
    }

    // ==================== 不区分大小写 collation ====================

    @Test
    public void testCiCollation() {
        assertTrue(ExprEvaluator.likeMatch("Alice", "alice", CI));
        assertTrue(ExprEvaluator.likeMatch("Alice", "AL%", CI));
        assertTrue(ExprEvaluator.likeMatch("Alice", "%LI%", CI));
        assertTrue(ExprEvaluator.likeMatch("Alice", "%ICE", CI));
        assertFalse(ExprEvaluator.likeMatch("Alice", "%bo%", CI));
    }

    // ==================== 复杂 pattern 回退 DP ====================

    @Test
    public void testComplexPatternsFallbackToDp() {
        assertTrue(ExprEvaluator.likeMatch("hello", "h_llo", BIN));
        assertTrue(ExprEvaluator.likeMatch("hello", "h%o", BIN));
        assertTrue(ExprEvaluator.likeMatch("hello", "h%l%o", BIN));
        assertFalse(ExprEvaluator.likeMatch("hello", "h_llo_", BIN));
        assertFalse(ExprEvaluator.likeMatch("", "_", BIN));
        assertTrue(ExprEvaluator.likeMatch("hello", "%_%", BIN));
        assertTrue(ExprEvaluator.likeMatch("aXb", "a_b", CI));
        assertTrue(ExprEvaluator.likeMatch("aXb", "a_b", BIN));
    }
}
