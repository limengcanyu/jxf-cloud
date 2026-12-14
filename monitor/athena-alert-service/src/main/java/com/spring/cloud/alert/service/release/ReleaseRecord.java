package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 一条发布记录：一次冒烟一行，只追加。
 *
 * @param application 服务名（同时是 metric 标签）
 * @param startedAt   冒烟开始时间，可空
 * @param finishedAt  冒烟结束时间
 * @param ok          冒烟结论
 * @param requestNo   冒烟下单请求号
 * @param orderId     冒烟下出来的订单号
 * @param passed      通过断言数
 * @param failed      失败断言数
 * @param ticketPath  发布单路径（release.sh --ticket），可空
 * @param receivedAt  入库时间
 */
public record ReleaseRecord(String application, Instant startedAt, Instant finishedAt, boolean ok,
                            String requestNo, String orderId, int passed, int failed,
                            String ticketPath, Instant receivedAt) {
}
