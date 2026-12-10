package com.spring.cloud.common.idempotent.store;

import java.time.Duration;

/**
 * 幂等存储 SPI：只关心「占坑」「消费」「释放」三件事，默认实现是 Redis。
 * <p>
 * 可靠消息组件复用本接口做消费幂等，替换实现时无需改动切面。
 */
public interface IdempotentStore {

    /**
     * 占坑：键不存在时写入并返回 true，已存在返回 false。必须是原子操作。
     */
    boolean setIfAbsent(String key, Duration ttl);

    /**
     * 消费：删除键并返回是否删除成功，用于一次性令牌。
     */
    boolean consume(String key);

    /**
     * 释放：业务失败时主动删除，让同一参数可以重试。
     */
    void release(String key);
}
