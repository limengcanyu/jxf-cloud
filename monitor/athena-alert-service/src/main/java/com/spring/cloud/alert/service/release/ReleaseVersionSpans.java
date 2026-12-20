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
        Integer from = lookup(byApp, fromRevision, fromImage);
        Integer target = lookup(byApp, to, to);
        if (from == null || target == null) {
            return null;
        }
        return Math.abs(from - target);
    }

    /**
     * 按镜像编号：同一个 {@code image_tag} 只占一个号，就是「这一版前面还发过几个别的版本」。
     * <p>
     * 不复用 {@link #positions}：那套编号是给「一次回滚跳过几个 {@code revision}」用的，同一个镜像
     * 重发一次（1.4.0 失败再发一次）会占一个新号——拿它算「还能再退几个版本」，1.4.0 后面的
     * 1.5.0 会变成「前面有 2 个」，把那个重发算成了独立的一版。这里数的是**不同的镜像**：
     * 重发不发新版本，不该让后面的版本往后挪。
     * <p>
     * 没有 {@code image_tag} 的老记录进不来（认不出是哪个镜像）：位次只按认得出的编号，
     * 查不到这个字段时调用方得到 {@code null}，正好是「算不出」而不是 0。
     * <p>
     * 编的是全历史序号，不受查询窗口影响：滚回三个月前发过的版本也算退得回去。但它是台账口径，
     * 不等于 k8s 的 {@code ReplicaSet} 数——{@code rollout undo} 只退得动
     * {@code revisionHistoryLimit}（默认 10）以内的那些。
     */
    static Map<String, Map<String, Integer>> imagePositions(List<ReleaseVersionEntry> sequence) {
        Map<String, Map<String, Integer>> positions = new HashMap<>();
        for (ReleaseVersionEntry entry : sequence) {
            if (entry.application() == null || entry.imageTag() == null) {
                continue;
            }
            Map<String, Integer> byApp = positions.computeIfAbsent(entry.application(), key -> new HashMap<>());
            if (!byApp.containsKey(entry.imageTag())) {
                byApp.put(entry.imageTag(), byApp.size());
            }
        }
        return positions;
    }

    private static Integer lookup(Map<String, Integer> byApp, String revision, String image) {
        if (byApp == null) {
            return null;
        }
        Integer pos = revision == null ? null : byApp.get("r:" + revision);
        if (pos != null) {
            return pos;
        }
        return image == null ? null : byApp.get("t:" + image);
    }
}
