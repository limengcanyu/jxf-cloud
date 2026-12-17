package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 统计用的回滚配对：一张回滚单，加上它撤掉的那条发布的时间点。不进 JSON、不落任何地方。
 *
 * @param application  服务名
 * @param rolledBackAt 回滚单的结束时间（回滚不跑冒烟，只有这个时间）
 * @param releasedAt   被撤那版发布的结束时间；配不上时为 {@code null}（这版之前没发过东西）
 */
public record ReleaseRollbackRun(String application, Instant rolledBackAt, Instant releasedAt) {
}
