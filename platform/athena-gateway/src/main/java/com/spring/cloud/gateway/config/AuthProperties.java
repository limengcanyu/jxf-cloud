package com.spring.cloud.gateway.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 网关鉴权配置。
 */
@Data
@Component
@ConfigurationProperties(prefix = "athena.gateway.auth")
public class AuthProperties {

    /**
     * 免鉴权路径，支持 Ant 风格通配。
     */
    private List<String> whitelist = new ArrayList<>(List.of(
            "/user/login",
            "/actuator/**",
            "/v3/api-docs/**",
            "/*/v3/api-docs/**",
            "/doc.html",
            "/webjars/**",
            "/favicon.ico"
    ));
}
