package com.spring.cloud.common.idempotent.aspect;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.common.idempotent.annotation.Idempotent;
import com.spring.cloud.common.idempotent.config.AthenaIdempotentProperties;
import com.spring.cloud.common.idempotent.enums.IdempotentType;
import com.spring.cloud.common.idempotent.exception.IdempotentException;
import com.spring.cloud.common.idempotent.store.IdempotentStore;
import com.spring.cloud.common.idempotent.support.IdempotentKeyResolver;
import com.spring.cloud.common.idempotent.support.IdempotentKeys;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.util.StringUtils;

import java.lang.reflect.Method;
import java.time.Duration;

/**
 * 幂等切面：先占坑，再执行，失败释放。
 * <p>
 * 顺序在事务切面之外（{@code HIGHEST_PRECEDENCE + 100}），重复请求不会先占一个数据库连接再被拒绝。
 */
@Slf4j
@Aspect
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class IdempotentAspect {

    private static final String DEFAULT_MESSAGE = "重复提交，请稍后再试";

    private static final int TOKEN_MAX_LENGTH = 128;

    private final IdempotentStore idempotentStore;

    private final IdempotentKeyResolver keyResolver;

    private final AthenaIdempotentProperties properties;

    public IdempotentAspect(IdempotentStore idempotentStore, IdempotentKeyResolver keyResolver, AthenaIdempotentProperties properties) {
        this.idempotentStore = idempotentStore;
        this.keyResolver = keyResolver;
        this.properties = properties;
    }

    @Around("@annotation(idempotent)")
    public Object around(ProceedingJoinPoint joinPoint, Idempotent idempotent) throws Throwable {
        Method method = ((MethodSignature) joinPoint.getSignature()).getMethod();
        String key = buildKey(method, joinPoint.getArgs(), joinPoint.getTarget(), idempotent);
        if (!acquire(key, idempotent, method)) {
            log.warn("幂等拦截：method={}, key={}", method.getName(), key);
            throw new IdempotentException(message(idempotent));
        }
        try {
            return joinPoint.proceed();
        } catch (Throwable throwable) {
            release(key, idempotent.type());
            throw throwable;
        }
    }

    private String buildKey(Method method, Object[] args, Object target, Idempotent idempotent) {
        String prefix = properties.getKeyPrefix();
        String resolved = keyResolver.resolve(idempotent.key(), method, args, target);
        if (idempotent.type() == IdempotentType.TOKEN) {
            if (!StringUtils.hasText(resolved)) {
                throw new IdempotentException("缺少幂等令牌");
            }
            if (resolved.length() > TOKEN_MAX_LENGTH) {
                throw new IdempotentException("幂等令牌格式不正确");
            }
            return IdempotentKeys.tokenKey(prefix, resolved);
        }
        return IdempotentKeys.paramKey(prefix, method, keyResolver.digest(resolved));
    }

    private boolean acquire(String key, Idempotent idempotent, Method method) {
        try {
            if (idempotent.type() == IdempotentType.TOKEN) {
                return idempotentStore.consume(key);
            }
            return idempotentStore.setIfAbsent(key, ttl(idempotent));
        } catch (RuntimeException exception) {
            if (properties.isFailOpen()) {
                log.warn("幂等存储不可用，按 fail-open 放行：method={}", method.getName(), exception);
                return true;
            }
            log.error("幂等存储不可用，按 fail-closed 拒绝：method={}", method.getName(), exception);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "503", "幂等校验暂不可用，请稍后重试");
        }
    }

    private void release(String key, IdempotentType type) {
        if (type != IdempotentType.PARAM) {
            return;
        }
        try {
            idempotentStore.release(key);
        } catch (RuntimeException exception) {
            log.warn("幂等键释放失败，等待 TTL 自动过期：key={}", key, exception);
        }
    }

    private Duration ttl(Idempotent idempotent) {
        if (idempotent.ttlSeconds() > 0) {
            return Duration.ofSeconds(idempotent.ttlSeconds());
        }
        return properties.getDefaultTtl();
    }

    private String message(Idempotent idempotent) {
        return StringUtils.hasText(idempotent.message()) ? idempotent.message() : DEFAULT_MESSAGE;
    }
}
