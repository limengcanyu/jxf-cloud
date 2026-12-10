package com.spring.cloud.common.message.consumer;

import com.spring.cloud.common.message.MySqlOutboxSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 MySQL 上验归档：只删窗口外、分批删、单轮有总量上限，且删掉的键确实不再去重。
 */
class ConsumedMessageArchiverTest {

    private static final String TABLE = "athena_consumed_message";

    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        jdbcTemplate = MySqlOutboxSupport.jdbcTemplate(MySqlOutboxSupport.dataSource());
        MySqlOutboxSupport.clean(jdbcTemplate);
    }

    @Test
    @DisplayName("只删窗口外的行，窗口内一行不动")
    void keepsRowsInsideRetentionWindow() {
        Instant now = Instant.now();
        insertConsumed("m-old-1", now.minus(Duration.ofDays(10)));
        insertConsumed("m-old-2", now.minus(Duration.ofDays(8)));
        insertConsumed("m-new-1", now.minus(Duration.ofDays(1)));

        ConsumedMessageArchiver archiver = archiver(100, 20);
        int deleted = archiver.archiveOnce(now.minus(Duration.ofDays(7)));

        assertThat(deleted).isEqualTo(2);
        assertThat(remainingMessageIds()).containsExactly("m-new-1");
    }

    @Test
    @DisplayName("积压超过单批大小时分多批删完")
    void deletesInBatches() {
        Instant now = Instant.now();
        for (int i = 0; i < 5; i++) {
            insertConsumed("m-batch-" + i, now.minus(Duration.ofDays(30)));
        }

        int deleted = archiver(2, 20).archiveOnce(now.minus(Duration.ofDays(7)));

        assertThat(deleted).isEqualTo(5);
        assertThat(remainingMessageIds()).isEmpty();
    }

    @Test
    @DisplayName("单轮删除量受 max-batches × batch-limit 限制")
    void respectsMaxBatchesPerRun() {
        Instant now = Instant.now();
        for (int i = 0; i < 5; i++) {
            insertConsumed("m-cap-" + i, now.minus(Duration.ofDays(30)));
        }

        int deleted = archiver(2, 1).archiveOnce(now.minus(Duration.ofDays(7)));

        assertThat(deleted).isEqualTo(2);
        assertThat(remainingMessageIds()).hasSize(3);
    }

    @Test
    @DisplayName("归档后同一个键可以再次消费——去重表是窗口，不是账本")
    void archivedKeyCanBeConsumedAgain() {
        Instant now = Instant.now();
        JdbcMessageDeduplicator deduplicator = new JdbcMessageDeduplicator(jdbcTemplate, TABLE);
        assertThat(deduplicator.markConsumed("order-service", "m-replay")).isTrue();

        archiver(100, 20).archiveOnce(now.plus(Duration.ofMinutes(1)));

        assertThat(deduplicator.markConsumed("order-service", "m-replay")).isTrue();
    }

    @Test
    @DisplayName("批大小或轮次非正数直接拒绝，避免生成 LIMIT 0 这种永不推进的删除")
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() -> archiver(0, 20)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> archiver(100, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ConsumedMessageArchiver(jdbcTemplate, "athena; drop table", 100, 20))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private ConsumedMessageArchiver archiver(int batchLimit, int maxBatches) {
        return new ConsumedMessageArchiver(jdbcTemplate, TABLE, batchLimit, maxBatches);
    }

    private void insertConsumed(String messageId, Instant consumedAt) {
        jdbcTemplate.update("INSERT INTO " + TABLE + " (consumer, message_id, consumed_at) VALUES (?, ?, ?)",
                "order-service", messageId, Timestamp.from(consumedAt));
    }

    private java.util.List<String> remainingMessageIds() {
        return jdbcTemplate.queryForList("SELECT message_id FROM " + TABLE + " ORDER BY id", String.class);
    }
}
