package com.spring.cloud.common.idempotent.service;

import com.spring.cloud.common.idempotent.config.AthenaIdempotentProperties;
import com.spring.cloud.common.idempotent.store.IdempotentStore;
import com.spring.cloud.common.idempotent.support.IdempotentKeys;
import org.springframework.util.StringUtils;

import java.util.UUID;

/**
 * 幂等令牌：前端先取令牌，提交时带上，一枚令牌只能成功使用一次。
 * <p>
 * 组件不注册 Controller，避免和业务路径冲突；业务暴露 {@code GET /idempotent/token} 时调用 {@link #issue()} 即可。
 */
public class IdempotentTokenService {

    private final IdempotentStore idempotentStore;

    private final AthenaIdempotentProperties properties;

    public IdempotentTokenService(IdempotentStore idempotentStore, AthenaIdempotentProperties properties) {
        this.idempotentStore = idempotentStore;
        this.properties = properties;
    }

    /**
     * 签发令牌：32 位十六进制 UUID，按 {@code token-ttl} 存放。
     */
    public String issue() {
        String token = UUID.randomUUID().toString().replace("-", "");
        boolean stored = idempotentStore.setIfAbsent(IdempotentKeys.tokenKey(properties.getKeyPrefix(), token), properties.getTokenTtl());
        if (!stored) {
            throw new IllegalStateException("幂等令牌生成冲突，请重试");
        }
        return token;
    }

    /**
     * 作废令牌（用于业务主流程之外的补偿场景，正常提交由切面消费）。
     */
    public boolean revoke(String token) {
        if (!StringUtils.hasText(token)) {
            return false;
        }
        return idempotentStore.consume(IdempotentKeys.tokenKey(properties.getKeyPrefix(), token));
    }
}
