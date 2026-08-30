package com.github.obhen233.shard;

import java.util.Arrays;

/**
 * 分片路由（P18-B）：主键字节 → 分片 id。
 * <p>
 * 公式：{@code floorMod(Arrays.hashCode(pk), count)}——与 {@code PartitionDef} 的
 * {@code HASH} 分区分片种子一致（P26），确定性、跨重启稳定。负哈希经 {@link Math#floorMod}
 * 归一为正余数。
 */
public final class ShardRouter {

    private ShardRouter() {
    }

    /** 计算分片 id：{@code [0, count)}。 */
    public static int shardOf(byte[] pk, int count) {
        if (count <= 1) {
            return 0;
        }
        return Math.floorMod(Arrays.hashCode(pk), count);
    }
}
