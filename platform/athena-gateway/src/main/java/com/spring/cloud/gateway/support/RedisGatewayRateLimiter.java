package com.spring.cloud.gateway.support;

import com.spring.cloud.gateway.config.GatewayRateLimitProperties;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

/**
 * 网关层令牌桶：在 WebFlux 线程上直接执行 Lua，不阻塞事件循环。
 * <p>
 * 语义与接口级限流组件一致：稳态 QPS = replenishRate，允许 burstCapacity 的突发。
 */
public class RedisGatewayRateLimiter implements GatewayRateLimiter {

    private static final String SCRIPT_PATH = "lua/gateway_token_bucket.lua";

    private static final Class<List<Long>> SCRIPT_RESULT_TYPE = castResultType();

    private static final RedisScript<List<Long>> SCRIPT = loadScript();

    private final ReactiveStringRedisTemplate redisTemplate;

    private final GatewayRateLimitProperties properties;

    @SuppressWarnings("unchecked")
    private static Class<List<Long>> castResultType() {
        return (Class<List<Long>>) (Class<?>) List.class;
    }

    public RedisGatewayRateLimiter(ReactiveStringRedisTemplate redisTemplate, GatewayRateLimitProperties properties) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
    }

    /**
     * 尝试获取令牌，true 表示放行。Redis 不可用时由调用方决定降级策略。
     */
    @Override
    public Mono<Boolean> tryAcquire(String key) {
        long now = Instant.now().toEpochMilli();
        long ttl = Math.max(properties.getBurstCapacity() * 1000L, 1000L) * 2;
        List<String> keys = List.of(properties.getKeyPrefix() + key);
        return redisTemplate.execute(SCRIPT, keys,
                        String.valueOf(now),
                        String.valueOf(properties.getReplenishRate()),
                        String.valueOf(properties.getBurstCapacity()),
                        String.valueOf(properties.getRequestedTokens()),
                        String.valueOf(ttl))
                .next()
                .map(result -> result != null && !result.isEmpty() && result.get(0) == 1L)
                .defaultIfEmpty(true);
    }

    private static RedisScript<List<Long>> loadScript() {
        DefaultRedisScript<List<Long>> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(SCRIPT_PATH));
        script.setResultType(SCRIPT_RESULT_TYPE);
        return script;
    }
}
