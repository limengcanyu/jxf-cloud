package com.spring.cloud.common.ratelimit.store;

/**
 * 限流存储 SPI：一次调用完成「补令牌 + 扣减 + 写回」，实现必须保证原子性。
 */
public interface RateLimitStore {

    /**
     * 尝试取令牌。
     *
     * @param key             桶键
     * @param permitsPerSecond 每秒补充的令牌数
     * @param burstCapacity   桶容量
     * @param requested       本次请求消耗的令牌数
     * @return true 表示取到令牌可以放行
     */
    boolean tryAcquire(String key, int permitsPerSecond, int burstCapacity, int requested);
}
