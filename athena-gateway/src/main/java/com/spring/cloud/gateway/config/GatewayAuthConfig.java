package com.spring.cloud.gateway.config;

import com.spring.cloud.common.util.JwtRsaUtil;
import com.spring.cloud.gateway.support.TokenVerifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 网关鉴权相关 Bean。
 */
@Configuration(proxyBeanMethods = false)
public class GatewayAuthConfig {

    @Bean
    public TokenVerifier tokenVerifier() {
        return JwtRsaUtil::parseToken;
    }
}
