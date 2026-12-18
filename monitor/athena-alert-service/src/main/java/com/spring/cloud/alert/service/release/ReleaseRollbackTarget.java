package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 核对用的回滚单：一张回滚单，加上它填的目标版本。不进 JSON、不落任何地方。
 *
 * @param application  服务名
 * @param rolledBackTo 回滚的目标版本；{@code null} 表示这张单子没填，无从核对
 * @param rolledBackAt 回滚单的结束时间
 * @param fromRevision 被撤掉那一版的 deployment revision，可空（它之前一版都没发过）
 * @param fromImageTag 被撤掉那一版的镜像，可空
 */
public record ReleaseRollbackTarget(String application, String rolledBackTo, Instant rolledBackAt,
                                    String fromRevision, String fromImageTag) {
}
