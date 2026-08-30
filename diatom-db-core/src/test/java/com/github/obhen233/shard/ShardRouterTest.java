package com.github.obhen233.shard;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * P18-B 分片路由：范围 / 确定性 / 负哈希 floorMod 归一。
 */
public class ShardRouterTest {

    /** 返回值恒在 [0, count)。 */
    @Test
    public void testRange() {
        Random rnd = new Random(42);
        for (int count = 2; count <= 16; count++) {
            for (int i = 0; i < 200; i++) {
                byte[] pk = new byte[8];
                rnd.nextBytes(pk);
                int s = ShardRouter.shardOf(pk, count);
                assertTrue("shard " + s + " out of range for count " + count, s >= 0 && s < count);
            }
        }
    }

    /** 同主键 → 同分片（确定性，跨重启稳定）。 */
    @Test
    public void testDeterministic() {
        byte[] pk = "order-12345".getBytes(StandardCharsets.UTF_8);
        assertEquals(ShardRouter.shardOf(pk, 4), ShardRouter.shardOf(pk, 4));
        byte[] pk2 = "user-999".getBytes(StandardCharsets.UTF_8);
        assertEquals(ShardRouter.shardOf(pk2, 4), ShardRouter.shardOf(pk2, 4));
    }

    /** floorMod 把负哈希归一为非负余数（java.util.Arrays.hashCode 可为负）。 */
    @Test
    public void testFloorModNegative() {
        assertEquals("floorMod(-1,4)=3", 3, Math.floorMod(-1, 4));
        // 构造一个负哈希的字节数组（字节序高位置 1 常见负哈希）
        byte[] pk = new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
                (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0x7F};
        int raw = java.util.Arrays.hashCode(pk);
        if (raw < 0) {
            int s = ShardRouter.shardOf(pk, 4);
            assertTrue(s >= 0 && s < 4);
        }
        // 无条件验证：floorMod(hash, n) 恒等于 ShardRouter 输出
        int count = 5;
        int expect = Math.floorMod(raw, count);
        assertEquals(expect, ShardRouter.shardOf(pk, count));
    }
}
