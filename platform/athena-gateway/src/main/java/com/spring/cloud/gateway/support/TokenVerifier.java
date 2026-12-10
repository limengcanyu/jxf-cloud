package com.spring.cloud.gateway.support;

import io.jsonwebtoken.Claims;

/**
 * 校验 token 并返回 claims，校验失败返回 null。
 */
@FunctionalInterface
public interface TokenVerifier {

    Claims verify(String token);
}
