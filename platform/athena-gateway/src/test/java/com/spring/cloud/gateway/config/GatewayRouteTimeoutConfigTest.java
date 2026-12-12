package com.spring.cloud.gateway.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 路由级超时的配置守护：漏配不会报错，只会静默退回全局 10s——正是这个组件要防的。
 */
class GatewayRouteTimeoutConfigTest {

    /**
     * 期望值：库存在跑单表单行、登录只做一次查询，3s 足够；下单与积分含远程调用/全表扫描，保持 10s。
     */
    private static final Map<String, Integer> EXPECTED = Map.of(
            "order-service", 10_000,
            "stock-service", 3_000,
            "point-service", 10_000,
            "user-service", 3_000);

    /**
     * 连接超时按链路长度分两档：跨服务的 2s，单表服务 1s。RT 短的服务不该在握手上等更久。
     */
    private static final Map<String, Integer> EXPECTED_CONNECT = Map.of(
            "order-service", 2_000,
            "stock-service", 1_000,
            "point-service", 2_000,
            "user-service", 1_000);

    /**
     * 全局兜底：不写 metadata 的路由不能让 Reactor Netty 默认的 30s 生效。
     */
    private static final int EXPECTED_GLOBAL_CONNECT = 3_000;

    @Test
    @DisplayName("四条路由都显式配了 metadata.response-timeout，值符合约定")
    void everyRouteDeclaresResponseTimeout() throws IOException {
        List<Map<String, Object>> routes = routes();

        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Map<String, Object> route : routes) {
            byId.put(String.valueOf(route.get("id")), route);
        }
        assertEquals(EXPECTED.keySet(), byId.keySet(), "路由集合变了，超时口径要一起复核");

        EXPECTED.forEach((id, expected) -> {
            Object timeout = metadata(byId.get(id)).get("response-timeout");
            assertNotNull(timeout, id + " 没配 metadata.response-timeout，会静默退回全局值");
            int millis = Integer.parseInt(String.valueOf(timeout));
            assertEquals(expected, millis, id + " 的超时值和设计文档不一致");
            assertTrue(millis >= 1_000, id + " 的超时小于 1s，正常请求也会被误杀");
        });
    }

    @Test
    @DisplayName("全局超时仍在：per-route 是收紧，不能把兜底删掉")
    void globalTimeoutStaysAsFallback() throws IOException {
        Map<String, Object> root = load();
        Map<String, Object> gateway = map(map(map(root, "spring"), "cloud"), "gateway");
        Map<String, Object> httpclient = map(map(map(gateway, "server"), "webflux"), "httpclient");

        assertEquals("10s", String.valueOf(httpclient.get("response-timeout")),
                "没有 metadata 的路由要退回全局值，这条不能删");
    }

    @Test
    @DisplayName("四条路由都显式配了 metadata.connect-timeout，且不比全局值更宽")
    void everyRouteDeclaresConnectTimeout() throws IOException {
        int global = globalConnectTimeout();
        for (Map<String, Object> route : routes()) {
            String id = String.valueOf(route.get("id"));
            Object connect = metadata(route).get("connect-timeout");
            assertNotNull(connect, id + " 没配 metadata.connect-timeout，会退回全局值");
            int millis = Integer.parseInt(String.valueOf(connect));
            assertEquals(EXPECTED_CONNECT.get(id), millis, id + " 的连接超时值和设计文档不一致");
            assertTrue(millis <= global, id + " 的连接超时比全局值还宽，等于没收紧");
        }
    }

    @Test
    @DisplayName("全局连接超时仍是 3s：不写 metadata 的路由要退回它，不能落到 30s 默认值")
    void globalConnectTimeoutStaysAsFallback() throws IOException {
        assertEquals(EXPECTED_GLOBAL_CONNECT, globalConnectTimeout(),
                "没有它，声明了 3s 响应超时的路由在握手阶段还要等满 30s");
    }

    private static int globalConnectTimeout() throws IOException {
        Map<String, Object> root = load();
        Map<String, Object> gateway = map(map(map(root, "spring"), "cloud"), "gateway");
        Map<String, Object> httpclient = map(map(map(gateway, "server"), "webflux"), "httpclient");
        Object value = httpclient.get("connect-timeout");
        assertNotNull(value, "httpclient.connect-timeout 不能删");
        return Integer.parseInt(String.valueOf(value));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> routes() throws IOException {
        Map<String, Object> root = load();
        Map<String, Object> gateway = map(map(map(root, "spring"), "cloud"), "gateway");
        Map<String, Object> webflux = map(map(gateway, "server"), "webflux");
        return (List<Map<String, Object>>) webflux.get("routes");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> metadata(Map<String, Object> route) {
        Object metadata = route.get("metadata");
        return metadata == null ? Map.of() : (Map<String, Object>) metadata;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> parent, String key) {
        Object value = parent.get(key);
        assertNotNull(value, "application.yml 缺少 " + key + " 段");
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> load() throws IOException {
        try (InputStream in = Files.newInputStream(manifest())) {
            return new Yaml().load(in);
        }
    }

    private static Path manifest() {
        Path[] candidates = {Path.of("src/main/resources/application.yml"),
                Path.of("platform/athena-gateway/src/main/resources/application.yml")};
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("未找到网关的 application.yml");
    }
}
