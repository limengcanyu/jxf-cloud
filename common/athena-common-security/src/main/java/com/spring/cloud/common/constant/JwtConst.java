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
     * RSA 密钥不写入代码库，读取时机延迟到实际签发/校验时：
     * 优先环境变量 JWT_PRIVATE_KEY / JWT_PUBLIC_KEY（Base64 编码的 PKCS#8 / X.509），
     * 取不到再读同名系统属性 jwt.private-key / jwt.public-key（便于测试注入）。
     */
    public static String privateKey() {
        return resolve("JWT_PRIVATE_KEY", "jwt.private-key");
    }

    public static String publicKey() {
        return resolve("JWT_PUBLIC_KEY", "jwt.public-key");
    }

    private static String resolve(String envName, String propertyName) {
        String value = System.getenv(envName);
        if (value == null || value.isBlank()) {
            value = System.getProperty(propertyName);
        }
        return value == null ? "" : value;
    }

}
