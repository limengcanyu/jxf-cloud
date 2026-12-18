package com.spring.cloud.alert.service.release;

/**
 * 发布序列的一行：只给算版本位次要的两列。不进 JSON、不落任何地方。
 *
 * @param application 服务名
 * @param revision    deployment revision，可空（加列之前的老记录）
 * @param imageTag    当时的镜像，可空（没传 {@code --image}）
 */
public record ReleaseVersionEntry(String application, String revision, String imageTag) {
}
