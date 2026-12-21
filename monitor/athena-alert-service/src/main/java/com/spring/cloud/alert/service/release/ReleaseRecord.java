package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 一条发布记录：一次冒烟或一次回滚一行，只追加。
 *
 * @param id          自增主键；写入回执里带着它，调用方可以立刻拼出 {@code /release/record?id=}
 * @param kind        记录类型：{@link #KIND_RELEASE} 发布冒烟 / {@link #KIND_ROLLBACK} 回滚收尾
 * @param startedAt   冒烟开始时间，可空
 * @param finishedAt  冒烟结束时间
 * @param ok          冒烟结论
 * @param requestNo   冒烟下单请求号
 * @param orderId     冒烟下出来的订单号
 * @param passed      通过断言数
 * @param failed      失败断言数
 * @param ticketPath  发布单路径（release.sh --ticket），可空
 * @param imageTag    实际运行的镜像（containers[0].image 原样），可空：老调用方不知道这一项
 * @param revision    发布出去（回滚记录里是回滚后）的 deployment revision，可空
 * @param operator    发版/回滚的人，可空：老调用方与老记录都没有这一项
 * @param environment 发布/回滚所在的集群（kubectl context），可空：老调用方与老记录都没有这一项
 * @param trigger     这次是怎么发起的（CI pipeline / cron / 一条命令），可空
 * @param receivedAt  入库时间
 */
public record ReleaseRecord(long id, String application, String kind, Instant startedAt, Instant finishedAt,
                            boolean ok,
                            String requestNo, String orderId, int passed, int failed,
                            String ticketPath, String imageTag, String revision, String operator,
                            String environment, String trigger,
                            Instant receivedAt) {

    /** 发布冒烟记录：一行为一次发布，带断言计数与报告原文。 */
    public static final String KIND_RELEASE = "release";

    /** 回滚收尾记录：没有冒烟、没有断言，只表示「这个版本已经被撤下去了」。 */
    public static final String KIND_ROLLBACK = "rollback";
}
