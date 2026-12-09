package com.spring.cloud.common.util;

import com.spring.cloud.common.constant.JwtConst;
import com.spring.cloud.common.constant.TokenConst;
import com.spring.cloud.common.entity.TokenEntity;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import lombok.extern.slf4j.Slf4j;

import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

@Slf4j
public class JwtRsaUtil {

    private JwtRsaUtil() {
    }

    /**
     * 使用环境变量中配置的私钥创建 token
     */
    public static String creatToken(TokenEntity tokenEntity) {
        try {
            return creatToken(tokenEntity, getRSAPrivateKey(JwtConst.privateKey()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JWT 私钥未配置或格式错误，请设置 JWT_PRIVATE_KEY", e);
        }
    }

    /**
     * 创建token
     */
    public static String creatToken(TokenEntity tokenEntity, RSAPrivateKey privateKey) {
        Map<String, String> claims = new HashMap<>();
        claims.put(TokenConst.TENANT_ID, tokenEntity.getTenantId());
        claims.put(TokenConst.COMPANY_ID, tokenEntity.getCompanyId());
        claims.put(TokenConst.USER_ID, tokenEntity.getUserId());
        claims.put(TokenConst.LOGIN_UUID, tokenEntity.getLoginUUID());

        return Jwts.builder()
                .subject("Rock")
                .signWith(privateKey)
                .expiration(new Date(System.currentTimeMillis() + JwtConst.JWT_TTL))
                .claims(claims)
                .compact();
    }

    /**
     * 使用环境变量中配置的公钥解析 token
     */
    public static Claims parseToken(String jwsString) {
        try {
            return parseToken(jwsString, getRSAPublicKey(JwtConst.publicKey()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JWT 公钥未配置或格式错误，请设置 JWT_PUBLIC_KEY", e);
        }
    }

    /**
     * 解析token
     */
    public static Claims parseToken(String jwsString, RSAPublicKey publicKey) {
        try {
            Jws<Claims> jws = Jwts.parser()
                    .verifyWith(publicKey)
                    .build()
                    .parseSignedClaims(jwsString);
            return jws.getPayload();
        } catch (JwtException e) {
            log.debug("parse token error: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 获取 RSAPublicKey
     *
     * @param pubKey base64加密公钥
     */
    public static RSAPublicKey getRSAPublicKey(String pubKey) throws NoSuchAlgorithmException {
        if (pubKey == null || pubKey.isBlank()) {
            throw new IllegalArgumentException("JWT 公钥未配置");
        }
        X509EncodedKeySpec keySpec = new X509EncodedKeySpec(Base64.getDecoder().decode(pubKey));
        KeyFactory keyFactory = KeyFactory.getInstance("RSA");
        try {
            return (RSAPublicKey) keyFactory.generatePublic(keySpec);
        } catch (Exception e) {
            throw new IllegalArgumentException("JWT 公钥格式错误", e);
        }
    }

    /**
     * 获取 RSAPrivateKey
     *
     * @param priKey base64加密私钥
     */
    public static RSAPrivateKey getRSAPrivateKey(String priKey) throws NoSuchAlgorithmException {
        if (priKey == null || priKey.isBlank()) {
            throw new IllegalArgumentException("JWT 私钥未配置");
        }
        PKCS8EncodedKeySpec keySpec = new PKCS8EncodedKeySpec(Base64.getDecoder().decode(priKey));
        KeyFactory keyFactory = KeyFactory.getInstance("RSA");
        try {
            return (RSAPrivateKey) keyFactory.generatePrivate(keySpec);
        } catch (Exception e) {
            throw new IllegalArgumentException("JWT 私钥格式错误", e);
        }
    }

}
