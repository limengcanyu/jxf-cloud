package com.spring.cloud.common.ratelimit.config;

import com.spring.cloud.common.ratelimit.aspect.RateLimitAspect;
import com.spring.cloud.common.ratelimit.service.RateLimiter;
import com.spring.cloud.common.ratelimit.store.RateLimitStore;
import com.spring.cloud.common.ratelimit.store.RedisRateLimitStore;
import com.spring.cloud.common.ratelimit.support.RateLimitKeyResolver;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 限流自动装配：引入依赖 + 配置 Redis 即生效。
 */
@AutoConfiguration(after = DataRedisAutoConfiguration.class)
@ConditionalOnClass({Aspect.class, StringRedisTemplate.class})
@ConditionalOnProperty(prefix = "athena.ratelimit", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(AthenaRateLimitProperties.class)
public class RateLimitAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(StringRedisTemplate.class)
    public RateLimitStore rateLimitStore(StringRedisTemplate stringRedisTemplate) {
        return new RedisRateLimitStore(stringRedisTemplate);
    }

    @Bean
    @ConditionalOnMissingBean
    public RateLimitKeyResolver rateLimitKeyResolver() {
        return new RateLimitKeyResolver();
    }

    @Bean
    @ConditionalOnMissingBean
    public RateLimiter rateLimiter(RateLimitStore rateLimitStore, RateLimitKeyResolver keyResolver,
                                   AthenaRateLimitProperties properties) {
        return new RateLimiter(rateLimitStore, keyResolver, properties);
    }

    @Bean
    @ConditionalOnMissingBean
    public RateLimitAspect rateLimitAspect(RateLimiter rateLimiter, RateLimitKeyResolver keyResolver) {
        return new RateLimitAspect(rateLimiter, keyResolver);
    }
}
