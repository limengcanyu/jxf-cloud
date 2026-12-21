package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 一条发布记录的完整内容：在 {@link ReleaseRecord} 上补报告原文。
 * <p>
 * 单独一个类型是为了让历史列表不必带原文——一页十份报告会把响应撑到几百 KB，
 * 而摘要只需要结论与断言计数。按 id 取单条时也用这个类型，两个出口同一份形状。
 *
 * @param id         自增主键，拿它再去查这一条的原文
 * @param ticketPath 发布单路径（只存指针，正文不在这）
 * @param imageTag   实际运行的镜像，可空
 * @param revision   deployment revision，可空
 * @param operator   发版/回滚的人，可空
 * @param environment 哪个集群，可空（加这一列之前的老记录没有）
 * @param trigger    这次是怎么发起的，可空
 * @param rolledBackBy 这条发布后来被哪张回滚单滚掉了；没被回滚、或中间又发过一版时为 null。
 *                     回滚记录自己永远是 null（回滚不会「被回滚」）
 * @param rolledBackFrom 这是一张回滚单时：它撤掉的是哪一版；发布记录上永远是 null
 * @param reportJson 上传时的报告原文（整份 JSON）
 */
public record ReleaseRecordDetail(long id, String application, String kind, Instant startedAt, Instant finishedAt,
                                  boolean ok, String requestNo, String orderId, int passed, int failed,
                                  String ticketPath, String imageTag, String revision, String operator,
                                  String environment, String trigger,
                                  Instant receivedAt,
                                  ReleaseRollbackRef rolledBackBy, ReleaseRollbackSource rolledBackFrom,
                                  String reportJson) {

    /**
     * 带上回滚关联的副本。十五个分量逐个重写太容易错位，收在类型自己身上，调用方只说「补上这个」。
     *
     * @param ref 回滚关联，可空（查不到就是空）
     */
    public ReleaseRecordDetail withRolledBackBy(ReleaseRollbackRef ref) {
        return new ReleaseRecordDetail(id, application, kind, startedAt, finishedAt, ok, requestNo, orderId, passed,
                failed, ticketPath, imageTag, revision, operator, environment, trigger, receivedAt,
                ref, rolledBackFrom, reportJson);
    }

    /**
     * 带上「撤的是哪一版」的副本（只对回滚单有意义）。
     *
     * @param source 被撤掉的那一版，可空（之前同服务一条发布都没有）
     */
    public ReleaseRecordDetail withRolledBackFrom(ReleaseRollbackSource source) {
        return new ReleaseRecordDetail(id, application, kind, startedAt, finishedAt, ok, requestNo, orderId, passed,
                failed, ticketPath, imageTag, revision, operator, environment, trigger, receivedAt,
                rolledBackBy, source, reportJson);
    }
}
