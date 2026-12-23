package com.spring.cloud.stock.service.archive;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * 账本归档：删窗口外的旧账，但<b>每个商品恒留最后一行</b>。
 *
 * <p>为什么不能像幂等表那样一删到底：账本是余额的推导依据，对账的「账实」那一栏取每个商品的末笔
 * {@code balance_after} 当基准。某商品很久没动过、账被删光，它就从「账实一致」掉进「从未记账」——
 * 余额明明挂着数，却报成「这商品没账」。留下末笔，基准就一直都在。</p>
 *
 * <p>账链那一栏不需要额外处理：它的 SQL 已经用 {@code WHERE prev_balance IS NOT NULL} 跳过每个商品
 * 的第一行，删掉中间一段后，幸存的相邻行之间的关系仍然可验。</p>
 *
 * <p>分批删而不是一条 DELETE 删到底：不带 LIMIT 的删除会锁住大范围行，长事务把从库延迟和
 * binlog 一起推高。单轮最多删 {@code maxBatches × batchSize} 行。</p>
 */
@Slf4j
public class StockLedgerArchiver {

    private static final String DEFAULT_TABLE = "stock_ledger";

    private static final Pattern SAFE_TABLE = Pattern.compile("[A-Za-z0-9_]+");

    /**
     * 删窗口外的行，但把每个商品的 {@code MAX(id)} 摘出来保留。
     *
     * <p>{@code NOT IN (SELECT ... FROM stock_ledger ...)} 会报 1093（不能在 DELETE 的子查询里
     * 直读同表），所以套一层派生表 {@code t}：先算出一份「该留哪些行」的临时结果，再拿它过滤。</p>
     */
    private static final String DELETE_SQL = """
            DELETE FROM %s
             WHERE created_at < ?
               AND id NOT IN (SELECT keep_id FROM (
                     SELECT MAX(id) AS keep_id
                       FROM %s
                      GROUP BY commodity_code
                   ) t)
             LIMIT %d""";

    private final JdbcTemplate jdbcTemplate;

    private final String table;

    private final int batchSize;

    private final int maxBatches;

    private final StockLedgerArchiveMetrics metrics;

    public StockLedgerArchiver(JdbcTemplate jdbcTemplate, int batchSize, int maxBatches,
                               StockLedgerArchiveMetrics metrics) {
        this(jdbcTemplate, DEFAULT_TABLE, batchSize, maxBatches, metrics);
    }

    StockLedgerArchiver(JdbcTemplate jdbcTemplate, String table, int batchSize, int maxBatches,
                        StockLedgerArchiveMetrics metrics) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("athena.stock.ledger-archive.batch-size 必须大于 0：" + batchSize);
        }
        if (maxBatches <= 0) {
            throw new IllegalArgumentException("athena.stock.ledger-archive.max-batches 必须大于 0：" + maxBatches);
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
     * 删掉 {@code created_at < cutoff} 的行（每商品末笔除外），返回本次删除总数。
     *
     * <p>删不满一批说明窗口外该删的已经删完，提前结束，不必跑满 {@code maxBatches} 轮。</p>
     */
    public int archiveOnce(Instant cutoff) {
        String sql = DELETE_SQL.formatted(table, table, batchSize);
        int total = 0;
        for (int round = 0; round < maxBatches; round++) {
            int deleted = jdbcTemplate.update(sql, Timestamp.from(cutoff));
            total += deleted;
            if (deleted < batchSize) {
                break;
            }
        }
        if (total > 0) {
            log.info("库存账本归档完成：table={}, cutoff={}, deleted={}", table, cutoff, total);
        }
        metrics.recordDeleted(total);
        metrics.updateRows(countRows());
        return total;
    }

    /**
     * 精确行数，每轮只查一次。InnoDB 的 {@code COUNT(*)} 要扫索引，不能放进 Gauge 的 supplier。
     */
    private long countRows() {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return count == null ? 0L : count;
    }
}
