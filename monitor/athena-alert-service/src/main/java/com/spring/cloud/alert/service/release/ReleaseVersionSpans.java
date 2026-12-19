package com.spring.cloud.alert.service.release;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 版本位次：给一个服务的发布序列编号，用来算「一次回滚跳过了几个版本」。
 * <p>
 * 放在这里而不是 {@link ReleaseReportService} 的私有静态里，是因为有两处要用：
 * 统计端点 {@code /release/rollback-targets} 要它，指标层的「回滚跨度告警」也要它。
 * 两边都依赖这组纯函数，比让指标反过来依赖业务服务干净。
 */
final class ReleaseVersionSpans {

    private ReleaseVersionSpans() {
    }

    /**
     * 给每个服务的版本编位次：同一个版本只占一个号（{@code revision} 相同即同一版，没有 {@code revision}
     * 的老记录按 {@code image_tag} 认），{@code revision} 与 {@code image_tag} 两个写法都指向同一个位次。
     * <p>
     * 用「位次」而不是「发布条数」：同一镜像发了三次只算一版，否则「同一版折腾三次」会被算成
     * 「跳过两个版本」——那是 {@code reboots} 该管的事。
     */
    static Map<String, Map<String, Integer>> positions(List<ReleaseVersionEntry> sequence) {
        Map<String, Map<String, Integer>> positions = new HashMap<>();
        Map<String, Integer> seen = new HashMap<>();
        for (ReleaseVersionEntry entry : sequence) {
            Map<String, Integer> byApp = positions.computeIfAbsent(entry.application(), key -> new HashMap<>());
            String identity = entry.revision() != null ? "r:" + entry.revision() : "t:" + entry.imageTag();
            Integer pos = byApp.get(identity);
            if (pos == null) {
                pos = seen.merge(entry.application(), 1, Integer::sum) - 1;
                byApp.put(identity, pos);
            }
            if (entry.revision() != null) {
                byApp.putIfAbsent("r:" + entry.revision(), pos);
            }
            if (entry.imageTag() != null) {
                byApp.putIfAbsent("t:" + entry.imageTag(), pos);
            }
        }
        return positions;
    }

    /** 一次回滚跳过了几个版本：两端都认得出才有值，任一端缺失就是 {@code null}（算不出来不是 0）。 */
    static Integer hops(Map<String, Integer> byApp, String fromRevision, String fromImage, String to) {
        if (byApp == null || to == null) {
            return null;
        }
        Integer from = fromRevision == null ? null : byApp.get("r:" + fromRevision);
        if (from == null && fromImage != null) {
            from = byApp.get("t:" + fromImage);
        }
        Integer target = byApp.get("r:" + to);
        if (target == null) {
            target = byApp.get("t:" + to);
        }
        if (from == null || target == null) {
            return null;
        }
        return Math.abs(from - target);
    }
}
