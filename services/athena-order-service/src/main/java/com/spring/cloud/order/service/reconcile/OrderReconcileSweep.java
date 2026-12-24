package com.spring.cloud.order.service.reconcile;

import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;

/**
 * 定时对账的扫表游标：让一圈能把表里的订单都看过一遍，而不是每轮都重新看最新那几百笔。
 *
 * <p>取数语句是 {@code WHERE id <= ? ORDER BY id DESC LIMIT ?}，所以游标就是下一轮的 {@code maxId}：
 * 扫完一页把它推到这一页最老那笔的上一号。{@code null} 表示「从最新开始」——开局、以及一圈扫完回卷时。</p>
 *
 * <p>回卷条件是「这一页没扫满」或「一行都没扫到」：两者都说明 {@code id <= upper} 已经没有更多行。
 * 不回卷会永远停在某个老区间，新单反而没人看。</p>
 *
 * <p>只在内存里，与轮次缓存一样重启即空——为这点状态落表要连带考虑清理与并发写，而它丢了的代价只是
 * 「这一圈重头再扫一遍」。</p>
 *
 * <p>失败轮与跳过轮都不推进游标：前者没有结论（库存查不动时整轮 503），后者是并发撞车没跑。这两种情况
 * 下前进等于把一整页订单跳过一整圈，恰恰是最不该发生的事。</p>
 */
@Slf4j
public class OrderReconcileSweep {

    private final AtomicReference<Integer> cursor = new AtomicReference<>();

    /**
     * 下一轮从哪个 id 往下扫；{@code null} 表示从最新开始。
     */
    public Integer fromId() {
        return cursor.get();
    }

    /**
     * 按本轮报告推进游标。只在成功轮调用。
     *
     * @param report   本轮报告
     * @param pageSize 本轮实际可用页大小（已按上限夹过）
     */
    void advance(OrderReconcileReport report, int pageSize) {
        if (report.scanned() == 0 || report.fromId() == null) {
            log.info("订单履约对账：表里没有更多订单，下一轮回到最新");
            cursor.set(null);
            return;
        }
        if (report.scanned() < pageSize) {
            log.info("订单履约对账：这一页只扫到 {} 笔（不足 {} 笔），到表头了，下一轮回到最新",
                    report.scanned(), pageSize);
            cursor.set(null);
            return;
        }
        int next = report.fromId() - 1;
        if (next <= 0) {
            log.info("订单履约对账：已经扫到最小的 id，下一轮回到最新");
            cursor.set(null);
            return;
        }
        cursor.set(next);
        log.info("订单履约对账：本轮扫 id {}~{} 共 {} 笔，下一轮从 {} 往下扫", report.fromId(), report.toId(),
                report.scanned(), next);
    }
}
