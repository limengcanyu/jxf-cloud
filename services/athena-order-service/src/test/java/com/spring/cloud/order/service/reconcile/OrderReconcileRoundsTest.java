package com.spring.cloud.order.service.reconcile;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 缓存本身：容量、顺序、失败轮留痕、并发写入。
 *
 * <p>不起 Spring、不连库——它是一段纯内存数据结构，用真库测它只会把失败原因搅混。</p>
 */
class OrderReconcileRoundsTest {

    @Test
    @DisplayName("从来没跑过：latest 为空")
    void emptyUntilFirstRound() {
        OrderReconcileRounds rounds = new OrderReconcileRounds();

        assertTrue(rounds.latest().isEmpty());
        assertEquals(0, rounds.size());
    }

    @Test
    @DisplayName("写入后能原样读回，轮次号从 1 递增")
    void recordsAndReadsBack() {
        OrderReconcileRounds rounds = new OrderReconcileRounds();
        OrderReconcileReport first = report(1);

        rounds.record(first, 12);
        rounds.record(report(2), 13);

        OrderReconcileRound round = rounds.latest().orElseThrow();
        assertEquals(2, round.round());
        assertTrue(round.success());
        assertNull(round.failureMessage());
        assertEquals(13, round.durationMillis());
        assertEquals(2, rounds.size());
        // 第一条还在，报告是同一个对象（不在写入时复制一遍）
        assertSame(first, rounds.snapshot().get(0).report());
    }

    @Test
    @DisplayName("满了淘汰最老的，留下最后 8 轮且顺序不乱")
    void evictsOldestWhenFull() {
        OrderReconcileRounds rounds = new OrderReconcileRounds();
        for (int i = 1; i <= 10; i++) {
            rounds.record(report(i), i);
        }

        assertEquals(OrderReconcileRounds.CAPACITY, rounds.size());
        List<Integer> kept = new ArrayList<>();
        for (OrderReconcileRound round : rounds.snapshot()) {
            kept.add(round.round());
        }
        assertEquals(List.of(3, 4, 5, 6, 7, 8, 9, 10), kept, "10 轮里只留最后 8 轮");
        assertEquals(10, rounds.latest().orElseThrow().round());
    }

    @Test
    @DisplayName("失败轮也留一条：没有报告，留着原因")
    void recordsFailure() {
        OrderReconcileRounds rounds = new OrderReconcileRounds();

        rounds.recordFailure("库存服务查不动（code=503），本轮对账没有结论", 7);

        OrderReconcileRound round = rounds.latest().orElseThrow();
        assertFalse(round.success());
        assertNull(round.report(), "没跑成不该有报告");
        assertTrue(round.failureMessage().contains("没有结论"));
        assertEquals(7, round.durationMillis());
    }

    @Test
    @DisplayName("失败原因超长截到 200 字符，用省略号收尾")
    void truncatesFailureMessage() {
        OrderReconcileRounds rounds = new OrderReconcileRounds();
        String longMessage = "x".repeat(500);

        rounds.recordFailure(longMessage, 1);

        String message = rounds.latest().orElseThrow().failureMessage();
        assertEquals(OrderReconcileRounds.MAX_FAILURE_MESSAGE + 1, message.length());
        assertTrue(message.endsWith("…"));
    }

    @Test
    @DisplayName("失败原因没给（异常 message 是 null）也不留空")
    void replacesNullFailureMessage() {
        OrderReconcileRounds rounds = new OrderReconcileRounds();

        rounds.recordFailure(null, 1);

        assertTrue(rounds.latest().orElseThrow().failureMessage().contains("没有留下原因"));
    }

    @Test
    @DisplayName("并发写入：条数不超容量、最新那条在队尾、轮次号不重")
    void concurrentWritesKeepLatest() throws InterruptedException {
        OrderReconcileRounds rounds = new OrderReconcileRounds();
        int threads = 4;
        int perThread = 25;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            Thread worker = new Thread(() -> {
                ready.countDown();
                try {
                    go.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < perThread; i++) {
                    rounds.record(report(0), 1);
                }
            }, "rounds-writer-" + t);
            workers.add(worker);
            worker.start();
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        go.countDown();
        for (Thread worker : workers) {
            worker.join(10000);
        }

        assertEquals(OrderReconcileRounds.CAPACITY, rounds.size());
        List<OrderReconcileRound> snapshot = rounds.snapshot();
        assertEquals(threads * perThread, snapshot.get(snapshot.size() - 1).round(),
                "最后一条必须是第 100 次写入，不能被中途的写入盖掉");
        for (int i = 1; i < snapshot.size(); i++) {
            assertTrue(snapshot.get(i).round() > snapshot.get(i - 1).round(), "快照必须按写入顺序递增");
        }
    }

    @Test
    @DisplayName("clear 之后为空；轮次号继续涨，不回到 1（重启才归 1）")
    void clearKeepsSequenceGrowing() {
        OrderReconcileRounds rounds = new OrderReconcileRounds();
        rounds.record(report(1), 1);
        rounds.record(report(2), 1);

        rounds.clear();
        assertTrue(rounds.latest().isEmpty());
        assertEquals(0, rounds.size());

        rounds.record(report(3), 1);
        assertEquals(3, rounds.latest().orElseThrow().round());
    }

    private static OrderReconcileReport report(int total) {
        return new OrderReconcileReport(ZonedDateTime.now(), 1, 10, 3, 20, 0, total,
                List.of(), List.of(), List.of());
    }
}
