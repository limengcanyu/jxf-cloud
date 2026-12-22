package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 待写入的一条发布记录（received_at 由 Service 补，避免调用方各写各的时间）。
 * <p>
 * {@code batchNo} 是同一次上线的变更单号（{@code release.sh --batch-no}），可空：
 * 老调用方与老记录都没有这一项，按批查自然读不到它们。
 */
public record ReleaseRecordWrite(String application, String kind, Instant startedAt, Instant finishedAt,
                                 boolean ok, String requestNo, String orderId, int passed, int failed,
                                 String ticketPath, String imageTag, String revision, String operator,
                                 String environment, String trigger, String batchNo, String reportJson,
                                 Instant receivedAt) {
}
