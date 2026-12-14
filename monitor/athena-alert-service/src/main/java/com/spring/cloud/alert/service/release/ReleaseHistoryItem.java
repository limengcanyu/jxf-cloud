package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 历史列表里的一条摘要：不带 reportJson，只够回答「这次过没过、红了几条」。
 *
 * @param finishedAt 冒烟结束时间（列表就是按它倒序）
 * @param ticketPath 发布单路径，可空；一次看全「最近几次各自的发布单在哪」
 */
public record ReleaseHistoryItem(String application, Instant finishedAt, boolean ok,
                                 String requestNo, String orderId, int passed, int failed,
                                 String ticketPath, Instant receivedAt) {
}
