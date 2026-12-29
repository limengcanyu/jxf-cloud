package com.spring.cloud.common.message.store;

import com.spring.cloud.common.message.MySqlOutboxSupport;
import com.spring.cloud.common.message.model.OutboxMessage;
import com.spring.cloud.common.message.model.OutboxStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 MySQL 验证本地消息表的写入、抢占、重试与终态。
 */
class JdbcOutboxStoreTest {

    private static final Duration LOCK_TIMEOUT = Duration.ofSeconds(60);

    private JdbcTemplate jdbcTemplate;

    private JdbcOutboxStore store;

    @BeforeEach
    void setUp() {
        DataSource dataSource = MySqlOutboxSupport.dataSource();
        jdbcTemplate = MySqlOutboxSupport.jdbcTemplate(dataSource);
        MySqlOutboxSupport.clean(jdbcTemplate);
        store = new JdbcOutboxStore(jdbcTemplate, MySqlOutboxSupport.transactionTemplate(dataSource),
                "athena_outbox_message");
    }

    @Test
    @DisplayName("写入后状态为 PENDING，且下一轮就能抢到")
    void saveThenClaim() {
        store.save(newMessage("msg-1", Instant.now()));

        List<OutboxMessage> claimed = store.claim("inst-a", Instant.now(), LOCK_TIMEOUT, 10);

        assertThat(claimed).hasSize(1);
        assertThat(claimed.get(0).messageId()).isEqualTo("msg-1");
        assertThat(claimed.get(0).status()).isEqualTo(OutboxStatus.SENDING);
        assertThat(claimed.get(0).owner()).isEqualTo("inst-a");
        assertThat(store.findByMessageId("msg-1").orElseThrow().status()).isEqualTo(OutboxStatus.SENDING);
    }

    @Test
    @DisplayName("未到 next_retry_at 的消息不会被扫到")
    void notClaimedBeforeNextRetryAt() {
        store.save(newMessage("msg-future", Instant.now().plusSeconds(300)));

        assertThat(store.claim("inst-a", Instant.now(), LOCK_TIMEOUT, 10)).isEmpty();
    }

    @Test
    @DisplayName("已被抢占且未超时的消息不会被第二个实例重复抢到")
    void sendingNotClaimedTwice() {
        store.save(newMessage("msg-2", Instant.now()));
        assertThat(store.claim("inst-a", Instant.now(), LOCK_TIMEOUT, 10)).hasSize(1);

        assertThat(store.claim("inst-b", Instant.now(), LOCK_TIMEOUT, 10)).isEmpty();
    }

    @Test
    @DisplayName("SENDING 超过 lock-timeout 会被其它实例回收")
    void staleSendingIsRecovered() {
        store.save(newMessage("msg-stale", Instant.now()));
        store.claim("inst-a", Instant.now(), LOCK_TIMEOUT, 10);

        List<OutboxMessage> recovered = store.claim("inst-b",
                Instant.now().plus(LOCK_TIMEOUT).plusSeconds(1), LOCK_TIMEOUT, 10);

        assertThat(recovered).hasSize(1);
        assertThat(recovered.get(0).owner()).isEqualTo("inst-b");
        assertThat(store.findByMessageId("msg-stale").orElseThrow().owner()).isEqualTo("inst-b");
    }

    @Test
    @DisplayName("markSent 后不再进入扫描结果")
    void sentNotClaimedAgain() {
        store.save(newMessage("msg-3", Instant.now()));
        OutboxMessage claimed = store.claim("inst-a", Instant.now(), LOCK_TIMEOUT, 10).get(0);

        store.markSent(claimed.id(), Instant.now());

        OutboxMessage saved = store.findByMessageId("msg-3").orElseThrow();
        assertThat(saved.status()).isEqualTo(OutboxStatus.SENT);
        assertThat(store.claim("inst-a", Instant.now().plusSeconds(600), LOCK_TIMEOUT, 10)).isEmpty();
    }

    @Test
    @DisplayName("markRetry 累加重试次数并把下次时间推后")
    void markRetryIncrementsAndDelays() {
        store.save(newMessage("msg-4", Instant.now()));
        OutboxMessage claimed = store.claim("inst-a", Instant.now(), LOCK_TIMEOUT, 10).get(0);
        Instant next = Instant.now().plusSeconds(30);

        store.markRetry(claimed.id(), "java.lang.IllegalStateException: 下游 500", next, Instant.now());

        OutboxMessage saved = store.findByMessageId("msg-4").orElseThrow();
        assertThat(saved.status()).isEqualTo(OutboxStatus.PENDING);
        assertThat(saved.retryCount()).isEqualTo(1);
        assertThat(saved.lastError()).contains("下游 500");
        assertThat(store.claim("inst-a", Instant.now(), LOCK_TIMEOUT, 10)).isEmpty();
        assertThat(store.claim("inst-a", next.plusSeconds(1), LOCK_TIMEOUT, 10)).hasSize(1);
    }

    @Test
    @DisplayName("markDead 置 FAILED，永久退出扫描")
    void markDeadIsTerminal() {
        store.save(newMessage("msg-5", Instant.now()));
        OutboxMessage claimed = store.claim("inst-a", Instant.now(), LOCK_TIMEOUT, 10).get(0);

        store.markDead(claimed.id(), "重试耗尽", Instant.now());

        OutboxMessage saved = store.findByMessageId("msg-5").orElseThrow();
        assertThat(saved.status()).isEqualTo(OutboxStatus.FAILED);
        assertThat(saved.lastError()).isEqualTo("重试耗尽");
        assertThat(store.claim("inst-a", Instant.now().plusSeconds(3600), LOCK_TIMEOUT, 10)).isEmpty();
    }

    @Test
    @DisplayName("两个实例并发抢占同一批消息，不会拿到重复记录")
    void concurrentClaimHasNoDuplicate() throws Exception {
        for (int i = 0; i < 20; i++) {
            store.save(newMessage("msg-concurrent-" + i, Instant.now()));
        }
        DataSource dataSource = MySqlOutboxSupport.dataSource();
        JdbcOutboxStore first = new JdbcOutboxStore(MySqlOutboxSupport.jdbcTemplate(dataSource),
                MySqlOutboxSupport.transactionTemplate(dataSource), "athena_outbox_message");
        JdbcOutboxStore second = new JdbcOutboxStore(MySqlOutboxSupport.jdbcTemplate(dataSource),
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)), "athena_outbox_message");

        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<OutboxMessage>> left = pool.submit(() -> claimAfterGate(first, "inst-a", startGate));
            Future<List<OutboxMessage>> right = pool.submit(() -> claimAfterGate(second, "inst-b", startGate));
            startGate.countDown();

            List<Long> ids = new ArrayList<>();
            left.get(30, TimeUnit.SECONDS).forEach(message -> ids.add(message.id()));
            right.get(30, TimeUnit.SECONDS).forEach(message -> ids.add(message.id()));

            assertThat(ids).hasSize(20).doesNotHaveDuplicates();
        } finally {
            pool.shutdownNow();
        }
    }

    private List<OutboxMessage> claimAfterGate(JdbcOutboxStore target, String owner, CountDownLatch gate)
            throws InterruptedException {
        if (!gate.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("gate 没在 5 秒内打开");
        }
        return target.claim(owner, Instant.now(), LOCK_TIMEOUT, 20);
    }

    private OutboxMessage newMessage(String messageId, Instant nextRetryAt) {
        Instant now = Instant.now();
        return OutboxMessage.builder()
                .messageId(messageId)
                .topic("athena-order-created")
                .payload("{\"orderId\":\"" + messageId + "\"}")
                .nextRetryAt(nextRetryAt)
                .createdAt(now)
                .build();
    }
}
