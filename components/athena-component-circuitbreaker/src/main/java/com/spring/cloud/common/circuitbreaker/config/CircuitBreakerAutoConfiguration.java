package com.spring.cloud.common.circuitbreaker.config;

import com.spring.cloud.common.circuitbreaker.support.CircuitBreakerConflictGuard;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.timelimiter.TimeLimiterConfig;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JCircuitBreakerFactory;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JConfigBuilder;
import org.springframework.cloud.client.circuitbreaker.Customizer;
import org.springframework.context.annotation.Bean;

/**
 * 熔断自动装配：注入一份默认策略，业务按客户端覆盖时以业务配置为准。
 */
@AutoConfiguration
@ConditionalOnClass(Resilience4JCircuitBreakerFactory.class)
@ConditionalOnProperty(prefix = "athena.circuitbreaker", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(AthenaCircuitBreakerProperties.class)
public class CircuitBreakerAutoConfiguration {

    /**
     * 守卫以 Bean 形式装配，启动即校验；两个实现同时存在时应用直接起不来。
     */
    @Bean
    @ConditionalOnMissingBean
    public CircuitBreakerConflictGuard circuitBreakerConflictGuard() {
        CircuitBreakerConflictGuard.verify(CircuitBreakerConflictGuard.class.getClassLoader());
        return CircuitBreakerConflictGuard.instance();
    }

    @Bean
    public Customizer<Resilience4JCircuitBreakerFactory> athenaCircuitBreakerCustomizer(AthenaCircuitBreakerProperties properties) {
        return factory -> factory.configureDefault(id -> new Resilience4JConfigBuilder(id)
                .circuitBreakerConfig(CircuitBreakerConfig.custom()
                        .failureRateThreshold(properties.getFailureRateThreshold())
                        .slowCallRateThreshold(properties.getSlowCallRateThreshold())
                        .slowCallDurationThreshold(properties.getSlowCallDuration())
                        .slidingWindowSize(properties.getSlidingWindowSize())
                        .minimumNumberOfCalls(properties.getMinimumNumberOfCalls())
                        .waitDurationInOpenState(properties.getWaitDurationInOpenState())
                        .permittedNumberOfCallsInHalfOpenState(properties.getPermittedNumberOfCallsInHalfOpenState())
                        .build())
                .timeLimiterConfig(TimeLimiterConfig.custom()
                        .timeoutDuration(properties.getTimeout())
                        .build())
                .build());
    }
}
