package com.spring.cloud.common.idempotent.config;

import com.spring.cloud.common.idempotent.aspect.IdempotentAspect;
import com.spring.cloud.common.idempotent.service.IdempotentTokenService;
import com.spring.cloud.common.idempotent.store.IdempotentStore;
import com.spring.cloud.common.idempotent.store.RedisIdempotentStore;
import com.spring.cloud.common.idempotent.support.IdempotentKeyResolver;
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
 * 幂等自动装配：引入依赖即生效，业务侧只需要在方法上加 {@code @Idempotent}。
 * <p>
 * 排在 {@link DataRedisAutoConfiguration} 之后，确保能拿到 Boot 自动配置的 {@link StringRedisTemplate}。
 */
@AutoConfiguration(after = DataRedisAutoConfiguration.class)
@ConditionalOnClass({Aspect.class, StringRedisTemplate.class})
@ConditionalOnProperty(prefix = "athena.idempotent", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(AthenaIdempotentProperties.class)
public class IdempotentAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(StringRedisTemplate.class)
    public IdempotentStore idempotentStore(StringRedisTemplate stringRedisTemplate) {
        return new RedisIdempotentStore(stringRedisTemplate);
    }

    @Bean
    @ConditionalOnMissingBean
    public IdempotentKeyResolver idempotentKeyResolver() {
        return new IdempotentKeyResolver();
    }

    @Bean
    @ConditionalOnMissingBean
    public IdempotentTokenService idempotentTokenService(IdempotentStore idempotentStore, AthenaIdempotentProperties properties) {
        return new IdempotentTokenService(idempotentStore, properties);
    }

    @Bean
    @ConditionalOnMissingBean
    public IdempotentAspect idempotentAspect(IdempotentStore idempotentStore, IdempotentKeyResolver keyResolver,
                                             AthenaIdempotentProperties properties) {
        return new IdempotentAspect(idempotentStore, keyResolver, properties);
    }
}
