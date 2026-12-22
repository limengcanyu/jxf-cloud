package com.spring.cloud.alert.service.release;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 服务端的「读口表态」：十一个 `/release/*` 接口，要么收 {@code environment}，要么进下面这张名单。
 *
 * <p>为什么要有这条：脚本侧已经用 {@code check_release_reads.py} 保证了「该传的都传了」，但服务端
 * 要是某个接口没接这个参数，脚本传了也是白传，而且不报错——查询悄悄退回全量，单子上的数和面板上的数
 * 对不上，谁也看不出来。两头都钉住，环境这条线才算闭环。</p>
 *
 * <p>用反射而不去读源码：注解在运行期就在类里，读文件要先解决 working directory，改一次缩进就红一片。
 * 名单里每条都必须真的命中一个接口——过期的理由比没有理由更坏。</p>
 */
class ReleaseReportControllerEnvironmentTest {

    /** 不收 environment 的接口，以及为什么。新增接口时要么给它加参数，要么在这里写清楚。 */
    private static final Map<String, String> EXPLAINED = new LinkedHashMap<>();

    static {
        EXPLAINED.put("/release/record", "按 id 查单条记录：id 已经唯一定位，跨集群也不会有歧义");
        EXPLAINED.put("/release/retention", "容量视图：问的是这张表攒了多少、能删多少，与集群无关");
        EXPLAINED.put("/release/retention/cleanup", "清理作用在整张表上，没有「按环境删」这回事");
        EXPLAINED.put("/release/schema", "索引结构是库级事实（一个库一份表结构），与 kubectl context 无关；"
                + "按环境筛只会筛出「同一张表在两个集群里结构不同」的假差异");
    }

    @Test
    @DisplayName("每个 /release 接口都收 environment，或者写明了为什么不收")
    void everyEndpointTakesEnvironmentOrIsExplained() {
        List<String> violations = new ArrayList<>();
        for (Method method : endpoints()) {
            String path = pathOf(method);
            if (takesEnvironment(method) || EXPLAINED.containsKey(path)) {
                continue;
            }
            violations.add(path + "（" + method.getName() + "）");
        }
        assertTrue(violations.isEmpty(),
                "这些接口既不收 environment、也不在名单里：查询会悄悄退回全量，按环境读的脚本传了也白传 "
                        + violations);
    }

    @Test
    @DisplayName("名单里没有过期的理由")
    void explainedEntriesStillExist() {
        Set<String> paths = new LinkedHashSet<>();
        for (Method method : endpoints()) {
            paths.add(pathOf(method));
        }
        List<String> stale = new ArrayList<>();
        for (String path : EXPLAINED.keySet()) {
            if (!paths.contains(path)) {
                stale.add(path);
            }
        }
        assertTrue(stale.isEmpty(), "名单里这些路径已经不存在了，理由成了假话：" + stale);
    }

    @Test
    @DisplayName("接口数量变了就得回来表态一次")
    void endpointCountIsPinned() {
        // 不是数字洁癖：新增一个接口时，如果没人强迫自己回来看一眼，默认结果就是「又一个不分环境的读口」。
        // 数字对不上会逼人打开 EXPLAINED 想一遍——这个动作本身就是目的。
        assertEquals(13, endpoints().size(),
                "端点数量变了：新增/删除接口后，要么给它加 environment 参数，要么写进 EXPLAINED 并改这个数");
    }

    /** 所有映射到 `/release/*` 的方法。 */
    private static List<Method> endpoints() {
        List<Method> found = new ArrayList<>();
        for (Method method : ReleaseReportController.class.getDeclaredMethods()) {
            if (method.isSynthetic() || method.isBridge()) {
                continue;
            }
            String path = pathOf(method);
            if (path != null && path.startsWith("/release/")) {
                found.add(method);
            }
        }
        assertTrue(!found.isEmpty(), "反射没扫到任何 /release 接口，注解或类名变了？");
        return found;
    }

    private static String pathOf(Method method) {
        GetMapping get = method.getAnnotation(GetMapping.class);
        if (get != null) {
            return firstPath(get.path(), get.value());
        }
        PostMapping post = method.getAnnotation(PostMapping.class);
        if (post != null) {
            return firstPath(post.path(), post.value());
        }
        return null;
    }

    private static String firstPath(String[] path, String[] value) {
        if (path.length > 0) {
            return path[0];
        }
        return value.length > 0 ? value[0] : null;
    }

    private static boolean takesEnvironment(Method method) {
        for (Parameter parameter : method.getParameters()) {
            RequestParam requestParam = parameter.getAnnotation(RequestParam.class);
            if (requestParam != null && "environment".equals(requestParam.value())) {
                return true;
            }
        }
        return false;
    }
}
