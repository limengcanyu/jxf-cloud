package com.spring.cloud.stock.service.reconcile;

import java.time.ZonedDateTime;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;

/**
 * 最近几轮库存对账的结论，只存在进程内存里。
 *
 * <p>用途只有一个：<b>告警响之后那几天，让人能翻回「那一轮查到了什么」</b>。库存侧的病比订单侧更隐蔽：
 * 账链断裂指向具体账本行 {@code id}，而账本归档恒留末笔、中间行不保——**证据会被归档任务删掉**，
 * 第二天现查可能什么都看不到，不是修好了，是证据没了；「扣减无账」依赖 {@code stock_deduct}，
 * 那张表也有幂等归档（见 stock-reconciler-last-round.md 第 2 节）。</p>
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
public class StockReconcileRounds {

    /**
     * 保留几轮。调度间隔 24h，8 轮 = 8 天现场，比任何一次告警的复盘窗口都长；
     * 不做成配置项：调大没有收益，调小会让「8 天」变成各环境不一样的说法（见设计第 8 节）。
     */
    static final int CAPACITY = 8;

    /**
     * 失败原因最多留多少字符。可能是整段 SQL 异常，不截断会把响应撑成一篇日志。
     */
    static final int MAX_FAILURE_MESSAGE = 200;

    private final Deque<StockReconcileRound> rounds = new ArrayDeque<>(CAPACITY);

    private int sequence;

    /**
     * 记一轮成功。
     *
     * @param report         本轮报告
     * @param durationMillis 本轮墙钟耗时
     * @return 刚记下的那条
     */
    public synchronized StockReconcileRound record(StockReconcileReport report, long durationMillis) {
        return push(report, durationMillis, true, null);
    }

    /**
     * 记一轮失败：没有报告，但「这一轮没跑成」本身就要留给值班看。
     *
     * @param failureMessage 失败原因，超长截断
     * @param durationMillis 本轮墙钟耗时
     * @return 刚记下的那条
     */
    public synchronized StockReconcileRound recordFailure(String failureMessage, long durationMillis) {
        return push(null, durationMillis, false, truncate(failureMessage));
    }

    /**
     * 最近一轮；从来没跑过时为空。
     */
    public synchronized Optional<StockReconcileRound> latest() {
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
    public synchronized List<StockReconcileRound> snapshot() {
        return List.copyOf(rounds);
    }

    public synchronized void clear() {
        rounds.clear();
    }

    private StockReconcileRound push(StockReconcileReport report, long durationMillis, boolean success,
                                     String failureMessage) {
        sequence++;
        StockReconcileRound round = new StockReconcileRound(sequence, ZonedDateTime.now(), durationMillis,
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
