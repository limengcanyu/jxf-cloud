package com.spring.cloud.gateway.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 路由表的静态约束：不起 Spring、不连注册中心，只读配置与部署清单。
 *
 * <p>两条都是被真实事故逼出来的：</p>
 * <ol>
 *   <li>路由表曾经在 dev 与 k8s 两个 profile 里各抄一份，加服务时漏改 k8s 一份，
 *       本地能通、进集群 404。现在只保留一份，这里断言 profile 里不再重复声明。</li>
 *   <li>路由的 StripPrefix 会剥掉第一段路径，而下游控制器本身映射在 {@code /point}、{@code /stock} 上，
 *       剥掉就 404。这里断言每条路由都没有 StripPrefix。</li>
 * </ol>
 */
class GatewayRouteTableTest {

    /**
     * 有 Deployment 但刻意不对外暴露的服务：alert 只消费消息，api-docs 由自己的入口访问。
     */
    private static final List<String> INTERNAL_SERVICES = List.of("athena-alert", "athena-api-docs");

    @Test
    @DisplayName("主配置里每条业务服务的路由都在，且不剥路径前缀")
    void routesCoverEveryBusinessService() throws IOException {
        Map<String, Map<String, Object>> routes = routesOf("application.yml");

        for (String deployment : businessDeployments()) {
            String segment = deployment.substring("athena-".length());
            Map<String, Object> route = routes.get(segment + "-service");
            assertNotNull(route, "业务服务 " + deployment + " 没有网关路由");
            assertEquals("lb://spring-cloud-" + segment + "-service", route.get("uri"));
            assertEquals(List.of("Path=/" + segment + "/**"), route.get("predicates"));
            assertFalse(route.containsKey("filters"),
                    "路由 " + segment + "-service 带了 filters，StripPrefix 会让下游 404");
        }
    }

    @Test
    @DisplayName("dev 与 k8s 两个 profile 不再各自声明路由（重复声明是漏改的根因）")
    void profilesDoNotDuplicateRoutes() throws IOException {
        for (String profile : List.of("application-dev.yml", "application-k8s.yml")) {
            Map<String, Map<String, Object>> routes = routesOf(profile);
            assertTrue(routes.isEmpty(), profile + " 里又出现路由声明：" + routes.keySet());
        }
    }

    @Test
    @DisplayName("路由清单恰好是四个业务服务，不多不少")
    void routeIdsMatchBusinessServices() throws IOException {
        assertEquals(new TreeSet<>(List.of("order-service", "point-service", "stock-service", "user-service")),
                new TreeSet<>(routesOf("application.yml").keySet()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> routesOf(String resource) throws IOException {
        Map<String, Object> root;
        try (InputStream in = GatewayRouteTableTest.class.getResourceAsStream("/" + resource)) {
            assertNotNull(in, "找不到 " + resource);
            root = new Yaml().load(in);
        }
        Map<String, Object> node = root;
        for (String key : List.of("spring", "cloud", "gateway", "server", "webflux")) {
            Object next = node == null ? null : node.get(key);
            if (next == null) {
                return Map.of();
            }
            node = (Map<String, Object>) next;
        }
        Object declared = node == null ? null : node.get("routes");
        if (declared == null) {
            return Map.of();
        }
        List<Map<String, Object>> list = (List<Map<String, Object>>) declared;
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Map<String, Object> route : list) {
            byId.put(String.valueOf(route.get("id")), route);
        }
        return byId;
    }

    /**
     * 从部署清单里读业务服务的 Deployment 名，避免手抄一份服务列表——清单加了服务、路由没加，这里就红。
     */
    @SuppressWarnings("unchecked")
    private static List<String> businessDeployments() throws IOException {
        Path manifest = findManifest("deploy/kubernetes/40-business-services.yaml");
        List<String> names = new ArrayList<>();
        try (InputStream in = Files.newInputStream(manifest)) {
            for (Object document : new Yaml().loadAll(in)) {
                Map<String, Object> item = (Map<String, Object>) document;
                if (!"Deployment".equals(item.get("kind"))) {
                    continue;
                }
                Map<String, Object> metadata = (Map<String, Object>) item.get("metadata");
                String name = String.valueOf(metadata.get("name"));
                if (!INTERNAL_SERVICES.contains(name)) {
                    names.add(name);
                }
            }
        }
        assertFalse(names.isEmpty(), "部署清单里没读到业务服务 Deployment");
        return names;
    }

    private static Path findManifest(String relativePath) {
        Path[] candidates = {Path.of(relativePath), Path.of("../../" + relativePath),
                Path.of("../../../" + relativePath)};
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("未找到 " + relativePath);
    }
}
