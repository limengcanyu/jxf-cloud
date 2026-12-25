package com.spring.cloud.order.service.archive;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.regex.Pattern;

/**
 * 下单幂等表归档：只保留近期窗口，窗口外的行分批删掉。
 *
 * <p>语义上要清楚：<b>删掉的键等于不再去重</b>。窗口必须长于一次下单最晚可能被重发的间隔，
 * 否则迟到的重发会被当成新请求，再下一单、再扣一次库存。</p>
 *
 * <p>比 {@code stock_deduct} 的归档多一个 {@code order_id IS NOT NULL}：占号与回填之间
 * {@code order_id} 是空的，那种行意味着「占了号却没下成单」，属于要人工看的数据，归档不该替它做决定。</p>
 *
 * <p>分批删而不是一条 DELETE 删到底：不带 LIMIT 的删除会锁住大范围行，长事务把从库延迟和
 * binlog 一起推高。单轮最多删 {@code maxBatches × batchSize} 行，积压再大也分摊到多轮里消化。</p>
 */
@Slf4j
public class OrderRequestArchiver {

    private static final String DEFAULT_TABLE = "order_request";

    private static final Pattern SAFE_TABLE = Pattern.compile("[A-Za-z0-9_]+");

    private final JdbcTemplate jdbcTemplate;

    private final String table;

    private final int batchSize;

    private final int maxBatches;

    private final OrderRequestArchiveMetrics metrics;

    public OrderRequestArchiver(JdbcTemplate jdbcTemplate, int batchSize, int maxBatches,
                                OrderRequestArchiveMetrics metrics) {
        this(jdbcTemplate, DEFAULT_TABLE, batchSize, maxBatches, metrics);
    }

    OrderRequestArchiver(JdbcTemplate jdbcTemplate, String table, int batchSize, int maxBatches,
                         OrderRequestArchiveMetrics metrics) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException(
                    "athena.order.request-archive.batch-size 必须大于 0：" + batchSize);
        }
        if (maxBatches <= 0) {
            throw new IllegalArgumentException(
                    "athena.order.request-archive.max-batches 必须大于 0：" + maxBatches);
        }
        if (table == null || !SAFE_TABLE.matcher(table).matches()) {
            throw new IllegalArgumentException("表名只允许字母、数字和下划线：" + table);
        }
        this.jdbcTemplate = jdbcTemplate;
        this.table = table;
        this.batchSize = batchSize;
        this.maxBatches = maxBatches;
        this.metrics = metrics;
    }

    /**
     * 删掉 {@code order_id IS NOT NULL AND created_at < cutoff} 的行，返回本次删除总数。
     *
     * <p>删不满一批说明窗口外已经清完，提前结束，不必跑满 {@code maxBatches} 轮。</p>
     *
     * <p><b>参数是 {@link LocalDateTime} 而不是 {@code Instant}：类型即口径。</b>
     * {@code order_request.created_at} 由 {@code OrderServiceImpl} 用
     * {@code OrderTimes.now()} 写北京墙钟；这里若收 {@code Instant} 再 {@code Timestamp.from}
     * 绑参，Connector/J 会按 JVM 时区把 cutoff 再折一次，UTC 部署下比行数据早 8 小时、
     * 窗口外的行多留 8 小时（{@code docs/design/time-zone-audit.md} 的 D1）。
     * 改成 {@code LocalDateTime} 之后，调用方拿不到也不需要 {@code Instant}，
     * 而 {@code java.sql.Timestamp} 这个类型在这个方法签名里根本进不来。</p>
     */
    public int archiveOnce(LocalDateTime cutoff) {
        int total = 0;
        for (int round = 0; round < maxBatches; round++) {
            int deleted = jdbcTemplate.update("DELETE FROM " + table
                            + " WHERE order_id IS NOT NULL AND created_at < ? LIMIT " + batchSize, cutoff);
            total += deleted;
            if (deleted < batchSize) {
                break;
            }
        }
        if (total > 0) {
            log.info("下单幂等表归档完成：table={}, cutoff={}, deleted={}", table, cutoff, total);
        }
        metrics.recordDeleted(total);
        metrics.updateRows(countRows());
        return total;
    }

    /**
     * 精确行数，每轮只查一次。InnoDB 的 {@code COUNT(*)} 要扫索引，所以不能放进 Gauge 的 supplier
     * （每次抓取都算一遍），改成一轮采样一次。
     */
    private long countRows() {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return count == null ? 0L : count;
    }
}
