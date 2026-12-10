package com.spring.cloud.common.ratelimit.store;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;

/**
 * Redis 令牌桶实现：Lua 脚本在服务端原子执行，多实例共享同一份额度。
 * <p>
 * 时间戳由应用侧传入而不是用 Redis {@code TIME}，脚本因此可在 Redis 之间复制执行。
 */
public class RedisRateLimitStore implements RateLimitStore {

    private static final int TTL_MARGIN_SECONDS = 60;

    private final StringRedisTemplate stringRedisTemplate;

    private final DefaultRedisScript<Long> script;

    public RedisRateLimitStore(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.script = new DefaultRedisScript<>();
        this.script.setLocation(new ClassPathResource("lua/token_bucket.lua"));
        this.script.setResultType(Long.class);
    }

    @Override
    public boolean tryAcquire(String key, int permitsPerSecond, int burstCapacity, int requested) {
        Long allowed = stringRedisTemplate.execute(script, List.of(key),
                String.valueOf(burstCapacity),
                String.valueOf(permitsPerSecond),
                String.valueOf(System.currentTimeMillis()),
                String.valueOf(requested),
                String.valueOf(ttlSeconds(permitsPerSecond, burstCapacity)));
        return allowed != null && allowed > 0;
    }

    /**
     * 桶从空装满所需时间再加一分钟，冷 key 不常驻 Redis。
     */
    private int ttlSeconds(int permitsPerSecond, int burstCapacity) {
        int refillSeconds = (int) Math.ceil((double) burstCapacity / permitsPerSecond);
        return refillSeconds + TTL_MARGIN_SECONDS;
    }
}
