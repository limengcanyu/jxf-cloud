package com.spring.cloud.stock.service.reconcile;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 轮次缓存本身：容量、淘汰、截断、并发。不起 Spring，也不碰数据库。
 *
 * <p>库存侧与订单侧同构，所以这里与 {@code OrderReconcileRoundsTest} 一个样子——
 * 同构的东西用同一套断言，看代码的人不用重新学。</p>
 */
class StockReconcileRoundsTest {

    @Test
    @DisplayName("从来没跑过：latest 为空、size 为 0")
    void emptyBeforeFirstRound() {
        StockReconcileRounds rounds = new StockReconcileRounds();

        assertTrue(rounds.latest().isEmpty());
        assertEquals(0, rounds.size());
        assertTrue(rounds.snapshot().isEmpty());
    }

    @Test
    @DisplayName("成功轮：轮次从 1 递增，latest 是最新那条")
    void recordsSuccessInOrder() {
        StockReconcileRounds rounds = new StockReconcileRounds();

        rounds.record(report(1), 10);
        StockReconcileRound second = rounds.record(report(2), 20);

        assertEquals(2, rounds.size());
        assertEquals(2, second.round());
        assertTrue(second.success());
        assertNull(second.failureMessage());
        assertEquals(2, second.report().total());
        assertEquals(20, second.durationMillis());
        assertEquals(2, rounds.latest().orElseThrow().round());
    }

    @Test
    @DisplayName("满 8 轮后淘汰最老的一轮")
    void evictsOldestWhenFull() {
        StockReconcileRounds rounds = new StockReconcileRounds();

        for (int i = 1; i <= StockReconcileRounds.CAPACITY + 3; i++) {
            rounds.record(report(i), 1);
        }

        assertEquals(StockReconcileRounds.CAPACITY, rounds.size());
        List<StockReconcileRound> snapshot = rounds.snapshot();
        assertEquals(4, snapshot.get(0).round(), "最老的 1~3 轮被淘汰");
        assertEquals(StockReconcileRounds.CAPACITY + 3, snapshot.get(snapshot.size() - 1).round());
    }

    @Test
    @DisplayName("失败轮：没有报告，只留原因")
    void recordsFailureWithoutReport() {
        StockReconcileRounds rounds = new StockReconcileRounds();

        StockReconcileRound round = rounds.recordFailure("Table 'seata_stock.stock_ledger' doesn't exist", 7);

        assertFalse(round.success());
        assertNull(round.report());
        assertEquals("Table 'seata_stock.stock_ledger' doesn't exist", round.failureMessage());
        assertEquals(7, round.durationMillis());
        assertEquals(1, rounds.size(), "失败也是一轮，要留");
    }

    @Test
    @DisplayName("失败原因超过 200 字符：截断并加省略号")
    void truncatesLongFailureMessage() {
        StockReconcileRounds rounds = new StockReconcileRounds();
        String longMessage = "x".repeat(StockReconcileRounds.MAX_FAILURE_MESSAGE + 50);

        String message = rounds.recordFailure(longMessage, 1).failureMessage();

        assertEquals(StockReconcileRounds.MAX_FAILURE_MESSAGE + 1, message.length(), "200 字符 + 一个省略号");
        assertTrue(message.endsWith("…"));
    }

    @Test
    @DisplayName("原因为 null：写成「没有留下原因」，不是 null")
    void nullFailureMessageBecomesPlaceholder() {
        StockReconcileRounds rounds = new StockReconcileRounds();

        assertEquals("没有留下原因", rounds.recordFailure(null, 1).failureMessage());
    }

    @Test
    @DisplayName("并发写：轮次号不重、不丢、总数正好")
    void concurrentWritesKeepSequence() throws Exception {
        StockReconcileRounds rounds = new StockReconcileRounds();
        int threads = 4;
        int perThread = 25;
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Thread worker = new Thread(() -> {
                try {
                    start.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int j = 0; j < perThread; j++) {
                    rounds.record(report(0), 1);
                }
            });
            worker.start();
            workers.add(worker);
        }
        start.countDown();
        for (Thread worker : workers) {
            worker.join(TimeUnit.SECONDS.toMillis(10));
        }

        List<Integer> numbers = rounds.snapshot().stream().map(StockReconcileRound::round).toList();
        assertEquals(StockReconcileRounds.CAPACITY, numbers.size(), "容量封顶");
        for (int i = 1; i < numbers.size(); i++) {
            assertEquals(numbers.get(i - 1) + 1, numbers.get(i), "保留的这几轮必须连号");
        }
    }

    @Test
    @DisplayName("clear 之后缓存空，但轮次号继续涨（重启归 1 由新实例负责）")
    void clearKeepsSequence() {
        StockReconcileRounds rounds = new StockReconcileRounds();
        rounds.record(report(1), 1);
        rounds.record(report(1), 1);

        rounds.clear();

        assertTrue(rounds.latest().isEmpty());
        assertEquals(3, rounds.record(report(1), 1).round());
    }

    private static StockReconcileReport report(int total) {
        return new StockReconcileReport(ZonedDateTime.now(), 20, List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), total);
    }
}
