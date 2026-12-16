package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 台账用的明细行：一次发布用的镜像、revision、结论与时间。服务层按镜像聚合，不进 JSON。
 *
 * @param application  服务名
 * @param imageTag     那次发布的镜像（{@code NULL} 的行查询时就过滤掉了，这里恒非空）
 * @param revision     deployment revision，可空
 * @param ok           冒烟结论
 * @param finishedAt   这次发布结束的时间
 */
public record ReleaseVersionRun(String application, String imageTag, String revision, boolean ok,
                                Instant finishedAt) {
}
