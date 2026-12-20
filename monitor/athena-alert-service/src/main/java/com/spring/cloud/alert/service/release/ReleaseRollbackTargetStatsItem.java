package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 回滚目标核对率的一行：这个服务窗口内撤了几次、几次滚到了台账里查不到的版本。
 * <p>
 * 「核对」= 回滚单填了 {@code rolledBackTo} 并且反查过发布台账；没填的单子只进 {@code rollbacks}
 * 不进 {@code checked}——无从核对不该算命中，也不该算不命中。
 *
 * @param rollbacks     窗口内回滚单数（{@code kind=rollback}），含没填目标的
 * @param checked       其中填了目标、真的核对过的
 * @param known         核对通过：目标版本在发布台账里查得到
 * @param unknown       核对不通过：查不到（告警 {@code AthenaReleaseRollbackUnknownVersion} 点亮的那些）
 * @param unfilled     窗口内压根没填 {@code rolledBackTo} 的单子：无从核对，既不算命中也不算不命中。
 *                     与 {@code unknown} 分开数——那是「填了但查不到」（登记错、版本没发过），
 *                     这是「没填」（操作习惯），混在一起看不出该改哪一个
 * @param hitRate       {@code known / checked}，两位小数；{@code checked=0} 时为 {@code null}
 *                      ——0 会被读成「一次都没命中」，那是相反的意思
 * @param maxHops       窗口内最大一次回滚跳过的版本数（按发布序列的位次差）；一次都算不出来时为 {@code null}
 *                      ——0 是「原地回滚同一版」的意思，与算不出来不同
 * @param lastHops      窗口内**最近一次**回滚跳过的版本数；最近那条没填目标或算不出时为 {@code null}
 *                      ——与 {@code maxHops} 分开：那是「最狠的一次」，这是「刚才那次」，
 *                      一天里退过五版、刚才只退一版，两个数不该混
 * @param lastUnknownAt 最近一次核对不通过的回滚收尾时间；没有则 {@code null}
 * @param lastUnfilledAt 最近一次没填目标的回滚收尾时间；一次都没漏填则 {@code null}。
 *                      与 {@code unfilled} 配对：那个数说明「漏了多少」，这个说明「还在不在漏」——
 *                      累计 20 次漏填可能是三个月前的老账，也可能是昨天又漏了两次
 */
public record ReleaseRollbackTargetStatsItem(String application, int rollbacks, int checked, int known,
                                             int unknown, int unfilled, Double hitRate, Integer maxHops,
                                             Integer lastHops, Instant lastUnknownAt, Instant lastUnfilledAt) {
}
