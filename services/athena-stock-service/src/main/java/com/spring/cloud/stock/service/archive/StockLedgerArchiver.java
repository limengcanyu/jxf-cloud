package com.spring.cloud.stock.service.archive;

import com.spring.cloud.stock.service.reconcile.StockReconcileReport;
import com.spring.cloud.stock.service.reconcile.StockReconcileRound;
import com.spring.cloud.stock.service.reconcile.StockReconcileRounds;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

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
 * <p><b>还要绕开对账刚指认的行</b>：账链断裂指向的正是窗口外的老行（新行不可能超 180 天），
 * 归档当晚把它删掉，第二天端点就什么都看不到——不是修好了，是证据没了。所以每轮开始时读一次
 * 对账缓存里<b>最近一个成功轮</b>的 {@code brokenLinks[].id}，在 {@code WHERE} 里让一让
 * （见 stock-ledger-archive-guard.md）。</p>
 *
 * <p>分批删而不是一条 DELETE 删到底：不带 LIMIT 的删除会锁住大范围行，长事务把从库延迟和
 * binlog 一起推高。单轮最多删 {@code maxBatches × batchSize} 行。</p>
 */
@Slf4j
public class StockLedgerArchiver {

    private static final String DEFAULT_TABLE = "stock_ledger";

    private static final Pattern SAFE_TABLE = Pattern.compile("[A-Za-z0-9_]+");

    /**
     * 删窗口外的行，但把每个商品的 {@code MAX(id)} 摘出来保留，再绕开对账点名过的行。
     *
     * <p>{@code NOT IN (SELECT ... FROM stock_ledger ...)} 会报 1093（不能在 DELETE 的子查询里
     * 直读同表），所以套一层派生表 {@code t}：先算出一份「该留哪些行」的临时结果，再拿它过滤。</p>
     *
     * <p>第三个 {@code %s} 是保护片段：空集合时是空串，否则是 {@code AND id NOT IN (?, ?, …)}。</p>
     */
    private static final String DELETE_SQL = """
            DELETE FROM %s
             WHERE created_at < ?
               AND id NOT IN (SELECT keep_id FROM (
                     SELECT MAX(id) AS keep_id
                       FROM %s
                      GROUP BY commodity_code
                   ) t)
               %s
             LIMIT %d""";

    private final JdbcTemplate jdbcTemplate;

    private final String table;

    private final int batchSize;

    private final int maxBatches;

    private final StockLedgerArchiveMetrics metrics;

    private final StockReconcileRounds rounds;

    private final AtomicInteger lastProtected = new AtomicInteger();

    public StockLedgerArchiver(JdbcTemplate jdbcTemplate, int batchSize, int maxBatches,
                               StockLedgerArchiveMetrics metrics) {
        this(jdbcTemplate, DEFAULT_TABLE, batchSize, maxBatches, metrics, new StockReconcileRounds());
    }

    public StockLedgerArchiver(JdbcTemplate jdbcTemplate, int batchSize, int maxBatches,
                               StockLedgerArchiveMetrics metrics, StockReconcileRounds rounds) {
        this(jdbcTemplate, DEFAULT_TABLE, batchSize, maxBatches, metrics, rounds);
    }

    StockLedgerArchiver(JdbcTemplate jdbcTemplate, String table, int batchSize, int maxBatches,
                        StockLedgerArchiveMetrics metrics) {
        this(jdbcTemplate, table, batchSize, maxBatches, metrics, new StockReconcileRounds());
    }

    StockLedgerArchiver(JdbcTemplate jdbcTemplate, String table, int batchSize, int maxBatches,
                        StockLedgerArchiveMetrics metrics, StockReconcileRounds rounds) {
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
        this.rounds = rounds == null ? new StockReconcileRounds() : rounds;
    }

    /**
     * 删掉 {@code created_at < cutoff} 的行（每商品末笔与对账点名过的行除外），返回本次删除总数。
     *
     * <p>删不满一批说明窗口外该删的已经删完，提前结束，不必跑满 {@code maxBatches} 轮。</p>
     */
    public int archiveOnce(Instant cutoff) {
        Set<Long> protectedIds = protectedIds();
        lastProtected.set(protectedIds.size());
        String sql = DELETE_SQL.formatted(table, table, guard(protectedIds.size()), batchSize);
        Object[] args = args(cutoff, protectedIds);
        int total = 0;
        for (int round = 0; round < maxBatches; round++) {
            int deleted = jdbcTemplate.update(sql, args);
            total += deleted;
            if (deleted < batchSize) {
                break;
            }
        }
        log.info("库存账本归档完成：table={}, cutoff={}, deleted={}, protected={}", table, cutoff, total,
                protectedIds.size());
        metrics.recordDeleted(total);
        metrics.updateRows(countRows());
        return total;
    }

    /**
     * 本轮受保护的行数（最近一次 {@link #archiveOnce(Instant)} 读到的集合大小），端点与日志用。
     */
    public int lastProtected() {
        return lastProtected.get();
    }

    /**
     * 最近一个<b>成功轮</b>点名的账链断点。
     *
     * <p>不取「最近一轮」：它可能是失败轮（{@code report=null}），而失败轮恰恰最可能紧接着跑归档；
     * 也不取 8 轮并集：更早的轮次已被更新的覆盖，留着只会让保护集合越滚越大。</p>
     */
    private Set<Long> protectedIds() {
        List<StockReconcileRound> snapshot = rounds.snapshot();
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            StockReconcileRound round = snapshot.get(i);
            if (round.success() && round.report() != null) {
                Set<Long> ids = new LinkedHashSet<>();
                for (StockReconcileReport.BrokenLink link : round.report().brokenLinks()) {
                    ids.add(link.id());
                }
                return ids;
            }
        }
        return Set.of();
    }

    private static String guard(int protectedSize) {
        if (protectedSize == 0) {
            return "";
        }
        return "AND id NOT IN (" + String.join(", ", Collections.nCopies(protectedSize, "?")) + ")";
    }

    private static Object[] args(Instant cutoff, Collection<Long> protectedIds) {
        Object[] args = new Object[protectedIds.size() + 1];
        args[0] = Timestamp.from(cutoff);
        int index = 1;
        for (Long id : protectedIds) {
            args[index++] = id;
        }
        return args;
    }

    /**
     * 精确行数，每轮只查一次。InnoDB 的 {@code COUNT(*)} 要扫索引，不能放进 Gauge 的 supplier。
     */
    private long countRows() {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return count == null ? 0L : count;
    }
}
