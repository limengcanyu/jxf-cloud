package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 一张回滚单撤掉的是哪一版：只给复盘要的两个版本号与它的 id，不嵌整份发布记录。
 * <p>
 * 整份 {@link ReleaseRecordDetail} 嵌进来会把 {@code reportJson} 一起带上——那张回滚单的响应里
 * 就会多出一份几十 KB 的冒烟报告原文，而复盘只需要「从哪个版本撤的」。
 *
 * @param id         被撤掉那条发布记录的 id，想看它的报告就拿它再取一次
 * @param imageTag   被撤掉时在跑的镜像，可空（老记录或没传 {@code --image}）
 * @param revision   被撤掉时的 deployment revision，可空
 * @param finishedAt 被撤那次发布的结束时间（差多久撤的）
 */
public record ReleaseRollbackSource(long id, String imageTag, String revision, Instant finishedAt) {
}
