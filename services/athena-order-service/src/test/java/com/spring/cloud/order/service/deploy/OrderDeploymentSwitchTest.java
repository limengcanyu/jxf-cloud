package com.spring.cloud.order.service.deploy;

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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 部署清单里的归档开关：开关漏了就是「有代码没在跑」，表还是一直长。
 *
 * <p>归档默认关闭（它会删幂等键），所以必须靠清单打开；而它是 order-service 专属配置，
 * 不能写进所有服务共享的 {@code athena-env}。</p>
 */
class OrderDeploymentSwitchTest {

    @Test
    @DisplayName("order 部署打开下单幂等表归档")
    void orderDeploymentEnablesArchive() throws IOException {
        Map<String, String> env = envOfDeployment("deploy/kubernetes/40-business-services.yaml", "athena-order");

        assertEquals("true", env.get("ATHENA_ORDER_REQUEST_ARCHIVE_ENABLED"), "归档没在集群里打开");
    }

    @Test
    @DisplayName("order 部署打开 outbox 表归档")
    void orderDeploymentEnablesOutboxArchive() throws IOException {
        Map<String, String> env = envOfDeployment("deploy/kubernetes/40-business-services.yaml", "athena-order");

        assertEquals("true", env.get("ATHENA_RELIABLE_MESSAGE_OUTBOX_ARCHIVE_ENABLED"),
                "outbox 表归档没在集群里打开，表会一直长");
    }

    @Test
    @DisplayName("服务专属开关不能写进共享 ConfigMap")
    void sharedConfigMapHasNoOrderSwitch() throws IOException {
        Map<String, String> data = configMapData("deploy/kubernetes/10-config.yaml", "athena-env");

        assertTrue(data.keySet().stream().noneMatch(key -> key.startsWith("ATHENA_STOCK_")),
                "athena-env 是所有服务共享的，不该出现下单幂等表开关：" + data.keySet());
    }

    @Test
    @DisplayName("只有 order 自己打开归档，别的服务不许带上")
    void onlyOrderDeploymentEnablesArchive() throws IOException {
        for (String manifest : List.of("deploy/kubernetes/40-business-services.yaml",
                "deploy/kubernetes/50-monitor-services.yaml")) {
            for (Map<String, Object> deployment : documents(manifest, "Deployment")) {
                if ("athena-order".equals(deploymentName(deployment))) {
                    continue;
                }
                assertFalse(envOf(deployment).containsKey("ATHENA_ORDER_REQUEST_ARCHIVE_ENABLED"),
                        deploymentName(deployment) + " 不该出现订单归档开关");
                assertFalse(envOf(deployment).containsKey("ATHENA_RELIABLE_MESSAGE_OUTBOX_ARCHIVE_ENABLED"),
                        deploymentName(deployment) + " 不该出现 outbox 归档开关（只有 order 写 outbox）");
            }
        }
    }

    private static Map<String, String> envOfDeployment(String manifest, String name) throws IOException {
        for (Map<String, Object> deployment : documents(manifest, "Deployment")) {
            if (name.equals(deploymentName(deployment))) {
                return envOf(deployment);
            }
        }
        throw new IllegalStateException(manifest + " 里没有 Deployment " + name);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> configMapData(String manifest, String name) throws IOException {
        for (Map<String, Object> item : documents(manifest, "ConfigMap")) {
            if (name.equals(metadata(item).get("name"))) {
                return new LinkedHashMap<>((Map<String, String>) item.get("data"));
            }
        }
        throw new IllegalStateException(manifest + " 里没有 ConfigMap " + name);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> envOf(Map<String, Object> deployment) {
        Map<String, Object> spec = (Map<String, Object>) deployment.get("spec");
        Map<String, Object> template = (Map<String, Object>) spec.get("template");
        Map<String, Object> podSpec = (Map<String, Object>) template.get("spec");
        List<Map<String, Object>> containers = (List<Map<String, Object>>) podSpec.get("containers");
        List<Map<String, Object>> envList = (List<Map<String, Object>>) containers.get(0).get("env");
        Map<String, String> env = new LinkedHashMap<>();
        if (envList != null) {
            for (Map<String, Object> item : envList) {
                env.put(String.valueOf(item.get("name")), String.valueOf(item.get("value")));
            }
        }
        return env;
    }

    @SuppressWarnings("unchecked")
    private static String deploymentName(Map<String, Object> deployment) {
        return String.valueOf(metadata(deployment).get("name"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> metadata(Map<String, Object> item) {
        Map<String, Object> metadata = (Map<String, Object>) item.get("metadata");
        assertNotNull(metadata, "清单缺少 metadata");
        return metadata;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> documents(String relativePath, String kind) throws IOException {
        Path manifest = findManifest(relativePath);
        List<Map<String, Object>> items = new ArrayList<>();
        try (InputStream in = Files.newInputStream(manifest)) {
            for (Object document : new Yaml().loadAll(in)) {
                if (document == null) {
                    continue;
                }
                Map<String, Object> item = (Map<String, Object>) document;
                if (kind.equals(item.get("kind"))) {
                    items.add(item);
                }
            }
        }
        return items;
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
