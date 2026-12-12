package com.spring.cloud.common.message.admin;

import com.spring.cloud.common.message.MySqlOutboxSupport;
import com.spring.cloud.common.message.archive.OutboxArchiveMetrics;
import com.spring.cloud.common.message.config.ReliableMessageProperties;
import com.spring.cloud.common.message.core.OutboxDispatcher;
import com.spring.cloud.common.message.model.OutboxMessage;
import com.spring.cloud.common.message.model.OutboxStatus;
import com.spring.cloud.common.message.patrol.OutboxPatrolMetrics;
import com.spring.cloud.common.message.store.JdbcOutboxStore;
import com.spring.cloud.common.message.transport.MessageSender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.actuate.endpoint.InvalidEndpointRequestException;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 死信管理端点：真实 MySQL 上验证重投的字段语义，以及重投后能被真实投递器送出去。
 */
class OutboxAdminEndpointTest {

    private JdbcOutboxStore outboxStore;

    private OutboxAdminEndpoint endpoint;

    private ReliableMessageProperties properties;

    private final AtomicInteger sent = new AtomicInteger();

    @BeforeEach
    void setUp() {
        DataSource dataSource = MySqlOutboxSupport.dataSource();
        JdbcTemplate jdbcTemplate = MySqlOutboxSupport.jdbcTemplate(dataSource);
        MySqlOutboxSupport.clean(jdbcTemplate);
        outboxStore = new JdbcOutboxStore(jdbcTemplate, MySqlOutboxSupport.transactionTemplate(dataSource),
                "athena_outbox_message");
        properties = new ReliableMessageProperties();
        endpoint = endpointOf(new DefaultListableBeanFactory());
        sent.set(0);
    }

    @Test
    @DisplayName("巡检与归档都装配时，概览带上它们的读数快照")
    void overviewCarriesReadingsWhenAssembled() {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("outboxPatrolMetrics", new OutboxPatrolMetrics(null));
        factory.registerSingleton("outboxArchiveMetrics", new OutboxArchiveMetrics());
        OutboxAdminEndpoint withReadings = endpointOf(factory);

        OutboxAdminEndpoint.Overview overview = withReadings.overview();

        assertTrue(overview.supported(), "读数缺失不能把 supported 带成 false");
        assertEquals(new OutboxPatrolMetrics.Snapshot(0, 0, 0, 0, 0, null), overview.patrol());
        assertEquals(new OutboxArchiveMetrics.Snapshot(0, 0, 0, null), overview.archive());
    }

    @Test
    @DisplayName("巡检关掉、归档没开时读数为 null：不是 0，不能读成「没有滞留」「表是空的」")
    void overviewHasNullReadingsWhenNeitherAssembled() {
        OutboxAdminEndpoint.Overview overview = endpoint.overview();

        assertTrue(overview.supported());
        assertNull(overview.patrol());
        assertNull(overview.archive());
    }

    @Test
    @DisplayName("概览给出各状态计数与死信摘要，摘要里不含 payload")
    void overviewShowsCountsAndDeadLettersWithoutPayload() {
        save("msg-pending", "SECRET-1");
        saveAndMarkSent("msg-sent", "SECRET-2");
        saveAndMarkDead("msg-dead", "SECRET-3");

        OutboxAdminEndpoint.Overview overview = endpoint.overview();

        assertTrue(overview.supported());
        assertEquals(1, overview.pending());
        assertEquals(0, overview.sending());
        assertEquals(1, overview.sent());
        assertEquals(1, overview.failed());
        assertEquals(1, overview.deadLetters().size());
        OutboxAdminEndpoint.DeadLetter dead = overview.deadLetters().get(0);
        assertEquals("msg-dead", dead.messageId());
        assertEquals("topic-dead", dead.topic());
        assertEquals("boom", dead.lastError());
        List<String> components = Arrays.stream(OutboxAdminEndpoint.DeadLetter.class.getRecordComponents())
                .map(component -> component.getName())
                .toList();
        assertFalse(components.contains("payload"), "摘要不能带 payload");
    }

    @Test
    @DisplayName("按 messageId 重投：字段归位，能被真实投递器送出去，重复重投返回 0")
    void replayResetsFieldsAndCanBeDispatched() {
        saveAndMarkDead("msg-dead", "SECRET-1");

        OutboxAdminEndpoint.ReplayResult result = endpoint.replay("msg-dead", null, null);

        assertEquals(1, result.requested());
        assertEquals(1, result.replayed());
        OutboxMessage replayed = outboxStore.findByMessageId("msg-dead").orElseThrow();
        assertEquals(OutboxStatus.PENDING, replayed.status());
        assertEquals(0, replayed.retryCount());
        assertNull(replayed.owner());
        assertNull(replayed.lastError());
        assertTrue(!replayed.nextRetryAt().isAfter(Instant.now()), "重投后应当立刻可被扫到");

        OutboxDispatcher dispatcher = new OutboxDispatcher(outboxStore, sender(), properties, "test-instance");
        dispatcher.dispatchOnce();

        assertEquals(1, sent.get());
        assertEquals(OutboxStatus.SENT, outboxStore.findByMessageId("msg-dead").orElseThrow().status());

        OutboxAdminEndpoint.ReplayResult again = endpoint.replay(" msg-dead ", null, null);
        assertEquals(1, again.requested());
        assertEquals(0, again.replayed(), "已不是 FAILED 的记录不该被改动");
        assertEquals(OutboxStatus.SENT, outboxStore.findByMessageId("msg-dead").orElseThrow().status());
    }

    @Test
    @DisplayName("replayAllDead 只动死信，PENDING 与 SENT 不受影响")
    void replayAllTouchesOnlyDeadLetters() {
        save("msg-pending", "P");
        saveAndMarkSent("msg-sent", "S");
        saveAndMarkDead("msg-dead-1", "D1");
        saveAndMarkDead("msg-dead-2", "D2");

        OutboxAdminEndpoint.ReplayResult result = endpoint.replay(null, true, 10);

        assertEquals(2, result.requested());
        assertEquals(2, result.replayed());
        OutboxAdminEndpoint.Overview overview = endpoint.overview();
        assertEquals(3, overview.pending(), "原有 1 条待投递 + 重投回队列的 2 条");
        assertEquals(1, overview.sent());
        assertEquals(0, overview.failed());
    }

    @Test
    @DisplayName("参数互斥与缺参都按非法请求拒绝")
    void rejectsAmbiguousRequests() {
        assertThrows(InvalidEndpointRequestException.class, () -> endpoint.replay(null, null, null));
        assertThrows(InvalidEndpointRequestException.class, () -> endpoint.replay("msg-dead", true, null));
        assertThrows(InvalidEndpointRequestException.class, () -> endpoint.replay(" , ", false, null));
    }

    @Test
    @DisplayName("存储实现不支持时概览降级为 supported=false，而不是抛异常")
    void degradesWhenStoreDoesNotSupportAdmin() {
        OutboxAdminEndpoint degraded = new OutboxAdminEndpoint(new BareStore(), properties,
                new DefaultListableBeanFactory().getBeanProvider(OutboxPatrolMetrics.class),
                new DefaultListableBeanFactory().getBeanProvider(OutboxArchiveMetrics.class));

        OutboxAdminEndpoint.Overview overview = degraded.overview();

        assertFalse(overview.supported());
        assertEquals(0, overview.failed());
        assertTrue(overview.deadLetters().isEmpty());
    }

    private OutboxAdminEndpoint endpointOf(DefaultListableBeanFactory factory) {
        return new OutboxAdminEndpoint(outboxStore, properties,
                factory.getBeanProvider(OutboxPatrolMetrics.class),
                factory.getBeanProvider(OutboxArchiveMetrics.class));
    }

    private MessageSender sender() {
        return message -> sent.incrementAndGet();
    }

    private void save(String messageId, String payload) {
        save(messageId, "topic-" + messageId.substring(messageId.lastIndexOf('-') + 1), payload);
    }

    private void save(String messageId, String topic, String payload) {
        outboxStore.save(OutboxMessage.builder()
                .messageId(messageId)
                .topic(topic)
                .payload(payload)
                .createdAt(Instant.now())
                .nextRetryAt(Instant.now())
                .build());
    }

    private void saveAndMarkSent(String messageId, String payload) {
        save(messageId, payload);
        outboxStore.markSent(idOf(messageId), Instant.now());
    }

    private void saveAndMarkDead(String messageId, String payload) {
        save(messageId, payload);
        outboxStore.markDead(idOf(messageId), "boom", Instant.now());
    }

    private Long idOf(String messageId) {
        return outboxStore.findByMessageId(messageId).orElseThrow().id();
    }

    /**
     * 只实现投递所需的最小接口，验证默认方法抛 {@link UnsupportedOperationException} 时端点的降级行为。
     */
    private static final class BareStore implements com.spring.cloud.common.message.store.OutboxStore {

        @Override
        public void save(OutboxMessage message) {
        }

        @Override
        public List<OutboxMessage> claim(String owner, Instant now, java.time.Duration lockTimeout, int limit) {
            return new ArrayList<>();
        }

        @Override
        public void markSent(Long id, Instant now) {
        }

        @Override
        public void markRetry(Long id, String error, Instant nextRetryAt, Instant now) {
        }

        @Override
        public void markDead(Long id, String error, Instant now) {
        }

        @Override
        public java.util.Optional<OutboxMessage> findByMessageId(String messageId) {
            return java.util.Optional.empty();
        }
    }
}
