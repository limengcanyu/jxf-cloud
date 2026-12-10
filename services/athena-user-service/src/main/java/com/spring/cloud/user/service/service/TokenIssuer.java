package com.spring.cloud.user.service.service;

import com.spring.cloud.common.entity.TokenEntity;

/**
 * 签发 token，单独抽出便于在单元测试中替换。
 */
@FunctionalInterface
public interface TokenIssuer {

    String issue(TokenEntity tokenEntity);
}
