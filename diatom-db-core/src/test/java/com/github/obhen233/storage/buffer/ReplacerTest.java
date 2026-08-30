package com.github.obhen233.storage.buffer;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 替换器单测：Clock（二次机会）与 LRU 的 pin/unpin/victim/size 语义。
 * 断言基于确定性序列（容量 4，槽位按序分配）。
 */
public class ReplacerTest {

    // ==================== Clock ====================

    @Test
    public void testClockBasic() {
        Replacer r = new ClockReplacer(4);
        assertEquals(0, r.size());
        assertEquals(-1, r.victim());

        r.unpin(0);
        r.unpin(1);
        r.unpin(2);
        assertEquals(3, r.size());

        // 全部引用位=1 → 一轮旋转清位后逐出最先入队帧 0
        assertEquals(0, r.victim());
        assertEquals(2, r.size());
        assertEquals(1, r.victim());
        assertEquals(2, r.victim());
        assertEquals(0, r.size());
        assertEquals(-1, r.victim());
    }

    @Test
    public void testClockSecondChance() {
        Replacer r = new ClockReplacer(4);
        r.unpin(0);
        r.unpin(1);
        r.unpin(2);
        assertEquals(0, r.victim()); // 清一轮引用位后逐出 0
        assertEquals(2, r.size());

        // 0 重新可逐出且带引用位（第二次机会）→ 下一次 victim 跳过 0 逐出 1
        r.unpin(0);
        assertEquals(1, r.victim());
        assertEquals(2, r.victim());
        assertEquals(0, r.victim());
        assertEquals(-1, r.victim());
    }

    @Test
    public void testClockPinRemovesFromEvictable() {
        Replacer r = new ClockReplacer(4);
        r.unpin(0);
        r.unpin(1);
        r.unpin(2);
        r.pin(1);
        assertEquals(2, r.size());

        // 1 被 pin 移出可逐出集合，不参与淘汰
        assertEquals(0, r.victim());
        assertEquals(2, r.victim());
        assertEquals(-1, r.victim());
    }

    // ==================== LRU ====================

    @Test
    public void testLruBasic() {
        Replacer r = new LRUReplacer(4);
        assertEquals(0, r.size());
        assertEquals(-1, r.victim());

        r.unpin(1);
        r.unpin(2);
        r.unpin(3);
        assertEquals(3, r.size());

        // 表头 = 最久未用
        assertEquals(1, r.victim());
        assertEquals(2, r.victim());
        assertEquals(3, r.victim());
        assertEquals(-1, r.victim());
    }

    @Test
    public void testLruAccessOrderMovesToTail() {
        Replacer r = new LRUReplacer(4);
        r.unpin(1);
        r.unpin(2);
        r.unpin(3);
        // 重新访问 1 → 移到表尾（最近使用），2 成为最久未用
        r.unpin(1);
        assertEquals(2, r.victim());
        assertEquals(3, r.victim());
        assertEquals(1, r.victim());
        assertEquals(-1, r.victim());
    }

    @Test
    public void testLruPinRemovesFromEvictable() {
        Replacer r = new LRUReplacer(4);
        r.unpin(1);
        r.unpin(2);
        r.unpin(3);
        r.pin(2);
        assertEquals(2, r.size());

        assertEquals(1, r.victim());
        assertEquals(3, r.victim());
        assertEquals(-1, r.victim());
    }

    @Test
    public void testRepeatedUnpinIdempotent() {
        for (Replacer r : new Replacer[] { new ClockReplacer(4), new LRUReplacer(4) }) {
            r.unpin(7);
            r.unpin(7); // 重复 unpin 不重复计数
            assertEquals(1, r.size());
            assertEquals(7, r.victim());
            assertEquals(0, r.size());
        }
    }

    @Test
    public void testBothPoliciesAlwaysEvictSomething() {
        for (Replacer r : new Replacer[] { new ClockReplacer(8), new LRUReplacer(8) }) {
            for (int i = 0; i < 8; i++) {
                r.unpin(i);
            }
            assertEquals(8, r.size());
            int victims = 0;
            for (int i = 0; i < 8; i++) {
                assertTrue(r.victim() >= 0);
                victims++;
            }
            assertEquals(8, victims);
            assertEquals(-1, r.victim());
        }
    }
}
