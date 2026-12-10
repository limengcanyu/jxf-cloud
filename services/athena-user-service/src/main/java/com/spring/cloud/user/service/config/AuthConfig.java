package com.spring.cloud.user.service.config;

import com.spring.cloud.common.util.JwtRsaUtil;
import com.spring.cloud.user.service.service.TokenIssuer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 登录相关 Bean：口令编码器与 token 签发器。
 */
@Configuration(proxyBeanMethods = false)
public class AuthConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public TokenIssuer tokenIssuer() {
        return JwtRsaUtil::creatToken;
    }
}
