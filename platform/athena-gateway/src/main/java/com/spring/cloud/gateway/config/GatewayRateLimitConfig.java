package com.spring.cloud.gateway.config;

import com.spring.cloud.gateway.filter.GatewayRateLimitFilter;
import com.spring.cloud.gateway.support.GatewayRateLimiter;
import com.spring.cloud.gateway.support.RedisGatewayRateLimiter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

/**
 * 网关层限流装配：默认开启，可用 {@code athena.gateway.ratelimit.enabled=false} 关闭
 * （集成测试里关掉，避免让路由测试额外依赖 Redis）。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "athena.gateway.ratelimit", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(GatewayRateLimitProperties.class)
public class GatewayRateLimitConfig {

    @Bean
    @ConditionalOnMissingBean
    public GatewayRateLimiter gatewayRateLimiter(ReactiveStringRedisTemplate redisTemplate,
                                                 GatewayRateLimitProperties properties) {
        return new RedisGatewayRateLimiter(redisTemplate, properties);
    }

    @Bean
    public GatewayRateLimitFilter gatewayRateLimitFilter(GatewayRateLimiter gatewayRateLimiter,
                                                         GatewayRateLimitProperties properties) {
        return new GatewayRateLimitFilter(gatewayRateLimiter, properties);
    }
}
