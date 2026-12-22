package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 历史列表里的一条摘要：不带 reportJson，只够回答「这次过没过、红了几条」。
 * <p>
 * 带 id 是为了接上 {@code GET /release/record?id=}：看到哪行红了，拿这一行的 id 去取原文。
 *
 * @param id         自增主键，直接喂给详情接口
 * @param kind       记录类型（release 发布 / rollback 回滚），一眼看出这次是发还是撤
 * @param finishedAt 结束时间（列表就是按它倒序）
 * @param ticketPath 发布单路径，可空；一次看全「最近几次各自的发布单在哪」
 * @param imageTag   这次上的（回滚记录里是回滚后的）镜像，可空
 * @param revision   deployment revision，可空
 * @param operator   发版/回滚的人，可空；一次看全「最近几次各自是谁发的」
 * @param environment 哪个集群，可空；staging 与 prod 的记录混在一个列表里时靠它分开
 * @param trigger    这次是怎么发起的，可空
 * @param batchNo    同一次上线的变更单号，可空；翻「最近几次」时一眼看出哪几条是同一批
 */
public record ReleaseHistoryItem(long id, String application, String kind, Instant finishedAt, boolean ok,
                                 String requestNo, String orderId, int passed, int failed,
                                 String ticketPath, String imageTag, String revision, String operator,
                                 String environment, String trigger,
                                 Instant receivedAt, String batchNo) {
}
