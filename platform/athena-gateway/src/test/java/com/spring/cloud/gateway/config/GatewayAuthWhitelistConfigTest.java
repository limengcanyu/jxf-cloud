package com.spring.cloud.gateway.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 白名单的静态面：只增不减是安全风险（命中白名单 = 不校验 token），
 * 这里把「名单里不许出现业务前缀」「仓库里不许有覆盖」变成构建期约束。
 *
 * <p>动态面（哪条真被用到）交给 {@code athena.gateway.auth.whitelisted} 指标。</p>
 */
@DisplayName("网关白名单配置约束")
class GatewayAuthWhitelistConfigTest {

    private static final List<String> BUSINESS_PREFIXES = List.of("/order/**", "/stock/**", "/point/**", "/user/**");

    @Test
    @DisplayName("默认名单不许放开全部路径")
    void defaultWhitelistHasNoCatchAll() {
        List<String> whitelist = new AuthProperties().getWhitelist();

        assertFalse(whitelist.contains("/**"), "放开 /** 等于关掉整个网关鉴权：" + whitelist);
        assertFalse(whitelist.contains("/"), "放开 / 等于关掉全部根路径鉴权：" + whitelist);
    }

    @Test
    @DisplayName("默认名单不许出现业务服务前缀：那等于把整个服务暴露成免鉴权")
    void defaultWhitelistHasNoBusinessPrefix() {
        List<String> whitelist = new AuthProperties().getWhitelist();

        for (String prefix : BUSINESS_PREFIXES) {
            assertFalse(whitelist.contains(prefix),
                    "白名单里不能有 " + prefix + "，需要放开的应该精确到具体路径（如 /user/login）");
        }
    }

    @Test
    @DisplayName("仓库里不许用 yml / k8s 覆盖白名单：覆盖后代码里看不出全貌")
    void whitelistComesOnlyFromCode() throws IOException {
        assertTrue(readIfExists("src/main/resources/application.yml").indexOf("whitelist") < 0,
                "网关 application.yml 不该覆盖 athena.gateway.auth.whitelist");

        String config = readIfExists("deploy/kubernetes/10-config.yaml");
        assertTrue(config.indexOf("whitelist") < 0 && config.indexOf("GATEWAY_AUTH_WHITELIST") < 0,
                "k8s ConfigMap 不该覆盖白名单");
    }

    private static String readIfExists(String relativePath) throws IOException {
        Path[] candidates = {Path.of(relativePath), Path.of("../../" + relativePath),
                Path.of("../../../" + relativePath)};
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                try (InputStream in = Files.newInputStream(candidate)) {
                    return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                }
            }
        }
        throw new IllegalStateException("未找到 " + relativePath);
    }
}
