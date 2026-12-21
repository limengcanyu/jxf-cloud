package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 待写入的一条发布记录（received_at 由 Service 补，避免调用方各写各的时间）。
 */
public record ReleaseRecordWrite(String application, String kind, Instant startedAt, Instant finishedAt,
                                 boolean ok, String requestNo, String orderId, int passed, int failed,
                                 String ticketPath, String imageTag, String revision, String operator,
                                 String environment, String trigger,
                                 String reportJson,
                                 Instant receivedAt) {
}
