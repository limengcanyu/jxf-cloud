package com.spring.cloud.point.service.deploy;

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
 * 部署清单里的开关：积分后台任务在集群里必须真的打开，否则「有代码没在跑」。
 *
 * <p>三件事都来自踩过的坑：</p>
 * <ol>
 *   <li>过期与对账默认关闭（会改余额、会全表扫），漏在清单里打开就等于线上从不清理过期批次。</li>
 *   <li>{@code athena-env} 是所有服务共享的 ConfigMap，把服务专属开关写进去，网关和用户服务也会带上。</li>
 *   <li>消费 lag 采集需要 Kafka broker，必须逐个集群显式打开，不能跟着清单默认开。</li>
 * </ol>
 */
class PointDeploymentSwitchTest {

    @Test
    @DisplayName("point 部署打开过期任务与对账")
    void pointDeploymentEnablesBackgroundTasks() throws IOException {
        Map<String, String> env = envOfDeployment("deploy/kubernetes/40-business-services.yaml", "athena-point");

        assertEquals("true", env.get("ATHENA_POINT_EXPIRY_ENABLED"), "过期任务没在集群里打开");
        assertEquals("true", env.get("ATHENA_POINT_RECONCILE_ENABLED"), "对账没在集群里打开");
    }

    @Test
    @DisplayName("服务专属开关不能写进共享 ConfigMap")
    void sharedConfigMapHasNoServiceSpecificSwitch() throws IOException {
        Map<String, String> data = configMapData("deploy/kubernetes/10-config.yaml", "athena-env");

        assertTrue(data.keySet().stream().noneMatch(key -> key.startsWith("ATHENA_POINT_")),
                "athena-env 是所有服务共享的，不该出现积分开关：" + data.keySet());
    }

    @Test
    @DisplayName("消费 lag 采集必须逐个集群显式打开，清单里不能默认开")
    void lagCollectionStaysOffByDefault() throws IOException {
        for (String manifest : List.of("deploy/kubernetes/40-business-services.yaml",
                "deploy/kubernetes/50-monitor-services.yaml")) {
            for (Map<String, Object> deployment : documents(manifest, "Deployment")) {
                Map<String, String> env = envOf(deployment);
                assertFalse("true".equals(env.get("ATHENA_RELIABLE_MESSAGE_KAFKA_LAG_ENABLED")),
                        deploymentName(deployment) + " 默认打开了 lag 采集");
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
