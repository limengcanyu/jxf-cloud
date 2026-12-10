package com.spring.cloud.common.message.consumer;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * 基于唯一索引的消费去重：插入成功即首次消费，主键冲突即重复。
 * <p>
 * 用数据库唯一约束而不是「先查再插」，并发下也不会两个线程同时通过。
 */
public class JdbcMessageDeduplicator implements MessageDeduplicator {

    private static final Pattern SAFE_TABLE_NAME = Pattern.compile("[A-Za-z0-9_]+");

    private final JdbcTemplate jdbcTemplate;

    private final String table;

    public JdbcMessageDeduplicator(JdbcTemplate jdbcTemplate, String table) {
        this.jdbcTemplate = jdbcTemplate;
        this.table = requireSafeTable(table);
    }

    /**
     * 表名会拼进 SQL，只能放字母数字下划线；归档器复用同一份校验。
     */
    public static String requireSafeTable(String table) {
        if (table == null || !SAFE_TABLE_NAME.matcher(table).matches()) {
            throw new IllegalArgumentException("athena.reliable-message.consumed-table 不合法：" + table);
        }
        return table;
    }

    @Override
    public boolean markConsumed(String consumer, String messageId) {
        try {
            jdbcTemplate.update("INSERT INTO " + table + " (consumer, message_id, consumed_at) VALUES (?, ?, ?)",
                    consumer, messageId, Timestamp.from(Instant.now()));
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    @Override
    public void remove(String consumer, String messageId) {
        jdbcTemplate.update("DELETE FROM " + table + " WHERE consumer = ? AND message_id = ?", consumer, messageId);
    }
}
