package com.spring.cloud.order.service.reconcile;

import java.time.ZonedDateTime;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;

/**
 * 最近几轮履约对账的结论，只存在进程内存里。
 *
 * <p>用途只有一个：<b>告警响之后那几天，让人能翻回「那一轮查到了什么」</b>。现查会给出现在的结果，
 * 而告警说的是「曾经有过」——中间有人补扣、或者又下了几百笔单把老的挤出扫描窗口，现查就什么都看不到
 * （见 reconcile-last-round.md 第 2 节）。</p>
 *
 * <p>不落表：落表要建表、迁移、归档、清理，而这份数据不需要跨重启、跨副本、也不需要查询能力。
 * 重启即空——「缓存空了」不等于「问题没了」，这条写进了 runbook。</p>
 *
 * <p>只有调度写（{@link #record}/{@link #recordFailure}）。端点现查不写：告警只由调度驱动，
 * 手工点一次把现场挤掉，正好毁掉它想保护的东西。</p>
 *
 * <p>并发用 {@code synchronized} + {@code ArrayDeque}：写入频率 24h 一次、读取是人的手速，
 * 锁不是瓶颈；而且「入队」与「淘汰」是一步，不该拆开让人猜。</p>
 */
public class OrderReconcileRounds {

    /**
     * 保留几轮。调度间隔 24h，8 轮 = 8 天现场，比任何一次告警的复盘窗口都长；
     * 不做成配置项：调大没有收益，调小会让「8 天」变成各环境不一样的说法（见设计第 7 节）。
     */
    static final int CAPACITY = 8;

    /**
     * 失败原因最多留多少字符。可能是整段下游返回，不截断会把响应撑成一篇日志。
     */
    static final int MAX_FAILURE_MESSAGE = 200;

    private final Deque<OrderReconcileRound> rounds = new ArrayDeque<>(CAPACITY);

    private int sequence;

    /**
     * 记一轮成功。
     *
     * @param report         本轮报告
     * @param durationMillis 本轮墙钟耗时
     * @return 刚记下的那条
     */
    public synchronized OrderReconcileRound record(OrderReconcileReport report, long durationMillis) {
        return push(report, durationMillis, true, null);
    }

    /**
     * 记一轮失败：没有报告，但「这一轮没跑成」本身就要留给值班看。
     *
     * @param failureMessage 失败原因，超长截断
     * @param durationMillis 本轮墙钟耗时
     * @return 刚记下的那条
     */
    public synchronized OrderReconcileRound recordFailure(String failureMessage, long durationMillis) {
        return push(null, durationMillis, false, truncate(failureMessage));
    }

    /**
     * 最近一轮；从来没跑过时为空。
     */
    public synchronized Optional<OrderReconcileRound> latest() {
        return Optional.ofNullable(rounds.peekLast());
    }

    /**
     * 当前留了几轮，测试与日志用。
     */
    public synchronized int size() {
        return rounds.size();
    }

    /**
     * 从旧到新的一份快照。端点只用 {@link #latest()}，这里是测试与排查时看顺序的。
     */
    public synchronized List<OrderReconcileRound> snapshot() {
        return List.copyOf(rounds);
    }

    public synchronized void clear() {
        rounds.clear();
    }

    private OrderReconcileRound push(OrderReconcileReport report, long durationMillis, boolean success,
                                     String failureMessage) {
        sequence++;
        OrderReconcileRound round = new OrderReconcileRound(sequence, ZonedDateTime.now(), durationMillis,
                success, failureMessage, report);
        if (rounds.size() == CAPACITY) {
            rounds.pollFirst();
        }
        rounds.addLast(round);
        return round;
    }

    private static String truncate(String message) {
        if (message == null) {
            return "没有留下原因";
        }
        return message.length() <= MAX_FAILURE_MESSAGE
                ? message
                : message.substring(0, MAX_FAILURE_MESSAGE) + "…";
    }
}
