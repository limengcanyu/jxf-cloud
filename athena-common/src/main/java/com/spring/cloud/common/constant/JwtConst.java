package com.spring.cloud.common.constant;

import java.util.UUID;

public class JwtConst {

    private JwtConst() {
    }

    public static final String JWT_ID = UUID.randomUUID().toString();
    public static final int JWT_TTL = 60 * 60 * 1000;  //millisecond

    public static final long TOKEN_EXPIRE_TIME = 5 * 60 * 1000L; // token过期时间
    public static final long REFRESH_TOKEN_EXPIRE_TIME = 10 * 60 * 1000L; // refresh Token 过期时间
    public static final String ISSUER = "rock"; //签发人

    /**
     * RSA 密钥不再写入代码库，启动前通过环境变量注入：
     * JWT_PRIVATE_KEY / JWT_PUBLIC_KEY（Base64 编码的 PKCS#8 / X.509）。
     */
    public static final String PRIVATE_KEY = resolve("JWT_PRIVATE_KEY", "jwt.private-key");
    public static final String PUBLIC_KEY = resolve("JWT_PUBLIC_KEY", "jwt.public-key");

    private static String resolve(String envName, String propertyName) {
        String value = System.getenv(envName);
        if (value == null || value.isBlank()) {
            value = System.getProperty(propertyName);
        }
        return value == null ? "" : value;
    }

}
