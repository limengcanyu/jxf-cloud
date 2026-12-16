package com.spring.cloud.alert.service.release;

/**
 * 统计用的明细行：某服务某次发布用的镜像。只为了在内存里数「相邻两次是不是同一个镜像」，
 * 不进 JSON、不落任何地方。
 *
 * @param application 服务名
 * @param imageTag    那次发布的镜像（{@code NULL} 的行查询时就过滤掉了，这里恒非空）
 */
public record ReleaseImageRun(String application, String imageTag) {
}
