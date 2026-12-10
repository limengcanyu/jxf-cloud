package com.spring.cloud.common.idempotent.store;

import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/**
 * Redis 实现：{@code SET NX EX} 与 {@code DEL} 都是单条命令，天然原子，不需要 Lua 脚本。
 * <p>
 * 只使用 {@link StringRedisTemplate}，不复用业务侧的 Jackson 序列化模板，避免
 * 幂等标记被序列化成带类型信息的 JSON。
 */
public class RedisIdempotentStore implements IdempotentStore {

    private static final String MARK = "1";

    private final StringRedisTemplate stringRedisTemplate;

    public RedisIdempotentStore(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Override
    public boolean setIfAbsent(String key, Duration ttl) {
        return Boolean.TRUE.equals(stringRedisTemplate.opsForValue().setIfAbsent(key, MARK, ttl));
    }

    @Override
    public boolean consume(String key) {
        return Boolean.TRUE.equals(stringRedisTemplate.delete(key));
    }

    @Override
    public void release(String key) {
        stringRedisTemplate.delete(key);
    }
}
