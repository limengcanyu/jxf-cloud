package com.spring.cloud.common;

import com.spring.cloud.common.entity.TokenEntity;
import com.spring.cloud.common.util.JwtRsaUtil;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class JwtRsaUtilTest {

    private static KeyPair generateKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static TokenEntity tokenEntity() {
        return TokenEntity.builder()
                .tenantId("T000001")
                .companyId("C000001")
                .userId("U000001")
                .loginUUID(UUID.randomUUID().toString().replace("-", ""))
                .build();
    }

    @Test
    @DisplayName("生成的 token 可被同一密钥对解析")
    void createAndParseToken() throws Exception {
        KeyPair keyPair = generateKeyPair();
        TokenEntity entity = tokenEntity();

        String jws = JwtRsaUtil.creatToken(entity, (RSAPrivateKey) keyPair.getPrivate());
        assertNotNull(jws);

        Claims claims = JwtRsaUtil.parseToken(jws, (RSAPublicKey) keyPair.getPublic());
        assertNotNull(claims);
        assertEquals(entity.getTenantId(), claims.get("tenantId"));
        assertEquals(entity.getCompanyId(), claims.get("companyId"));
        assertEquals(entity.getUserId(), claims.get("userId"));
        assertEquals(entity.getLoginUUID(), claims.get("loginUUID"));
    }

    @Test
    @DisplayName("使用不匹配的公钥解析返回 null")
    void parseTokenWithWrongKeyReturnsNull() throws Exception {
        KeyPair signingKeyPair = generateKeyPair();
        KeyPair otherKeyPair = generateKeyPair();

        String jws = JwtRsaUtil.creatToken(tokenEntity(), (RSAPrivateKey) signingKeyPair.getPrivate());

        assertNull(JwtRsaUtil.parseToken(jws, (RSAPublicKey) otherKeyPair.getPublic()));
    }
}
