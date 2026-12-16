package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 一次发布后来被哪张回滚单滚掉了：只给「有这件事」和「滚回哪个版本」，不给整份回滚记录。
 *
 * @param id          回滚记录的自增主键，想看那张回滚单的原文就拿它再取一次
 * @param finishedAt  回滚结束时间
 * @param rolledBackTo 回滚目标版本（来自回滚记录的 {@code report_json}）；没传就是 null
 */
public record ReleaseRollbackRef(long id, Instant finishedAt, String rolledBackTo) {
}
