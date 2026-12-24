package com.spring.cloud.stock.service.reconcile;

import com.spring.cloud.stock.service.reconcile.StockReconcileReport.BalanceMismatch;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.BrokenLink;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.DeductWithoutLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.MissingLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.OrphanLedger;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 对账查询。五条都是整表聚合，一条 SQL 拿全，而不是「先查所有商品再逐个 SUM」的 N+1。
 *
 * <p>SQL 与 {@code docs/design/stock-ledger.md} 第 5 节逐条对应，改一处要同步改文档。</p>
 */
@Repository
public class StockReconcileRepository {

    private final JdbcTemplate jdbcTemplate;

    public StockReconcileRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 账实不符：余额与账本末笔快照对不上。
     *
     * <p>从 {@code stock_tbl} 出发，因此看不到「商品行被删了、账本还在」——那个方向由
     * {@link #findOrphanLedger(int)} 单独负责（见 {@code docs/design/stock-orphan-ledger.md}）。</p>
     */
    public List<BalanceMismatch> findBalanceMismatches(int limit) {
        return jdbcTemplate.query("""
                SELECT s.commodity_code AS commodity_code,
                       s.count AS balance,
                       l.balance_after AS ledger_balance
                FROM stock_tbl s
                JOIN (SELECT commodity_code, balance_after
                      FROM (SELECT commodity_code, balance_after,
                                   ROW_NUMBER() OVER (PARTITION BY commodity_code ORDER BY id DESC) AS rn
                            FROM stock_ledger) t
                      WHERE t.rn = 1) l
                  ON l.commodity_code = s.commodity_code
                WHERE s.count <> l.balance_after
                ORDER BY s.commodity_code
                LIMIT ?""",
                (rs, rowNum) -> new BalanceMismatch(rs.getString("commodity_code"), rs.getInt("balance"),
                        rs.getInt("ledger_balance"),
                        rs.getInt("balance") - rs.getInt("ledger_balance")),
                limit);
    }

    /**
     * 账链断裂：本笔快照 <> 上一笔快照 + 本笔变动。每个商品的第一笔跳过——它前面是开账之前的世界。
     */
    public List<BrokenLink> findBrokenLinks(int limit) {
        return jdbcTemplate.query("""
                SELECT commodity_code, id, delta, balance_after, prev_balance
                FROM (SELECT commodity_code, id, delta, balance_after,
                             LAG(balance_after) OVER (PARTITION BY commodity_code ORDER BY id) AS prev_balance
                      FROM stock_ledger) t
                WHERE prev_balance IS NOT NULL
                  AND balance_after <> prev_balance + delta
                ORDER BY commodity_code, id
                LIMIT ?""",
                (rs, rowNum) -> new BrokenLink(rs.getString("commodity_code"), rs.getLong("id"),
                        rs.getInt("delta"), rs.getInt("balance_after"), rs.getInt("prev_balance"),
                        rs.getInt("balance_after") - (rs.getInt("prev_balance") + rs.getInt("delta"))),
                limit);
    }

    /**
     * 扣减有记录但没有对应账。
     *
     * <p>{@code d.created_at >= o.opened_at} 是开账下界：开账之前的扣减没有余额快照、补不出账，
     * 报成漏账只会制造噪音。</p>
     */
    public List<DeductWithoutLedger> findDeductsWithoutLedger(int limit) {
        return jdbcTemplate.query("""
                SELECT d.deduct_no AS deduct_no, d.commodity_code AS commodity_code, d.count AS count
                FROM stock_deduct d
                JOIN (SELECT commodity_code, MIN(created_at) AS opened_at
                      FROM stock_ledger
                      WHERE kind = 'IN'
                      GROUP BY commodity_code) o
                  ON o.commodity_code = d.commodity_code
                WHERE d.created_at >= o.opened_at
                  AND NOT EXISTS (SELECT 1 FROM stock_ledger l
                                  WHERE l.commodity_code = d.commodity_code
                                    AND l.kind = 'OUT'
                                    AND l.ref_no = d.deduct_no)
                ORDER BY d.id
                LIMIT ?""",
                (rs, rowNum) -> new DeductWithoutLedger(rs.getString("deduct_no"),
                        rs.getString("commodity_code"), rs.getInt("count")),
                limit);
    }

    /**
     * 有账没货：账本里记得清清楚楚，{@code stock_tbl} 里查不到这个商品。
     *
     * <p>与 {@link #findMissingLedger(int)} 方向相反、互斥。归档只删账本行、不动商品行，代码里也没有删商品行的
     * 路径，所以这条一报出来基本就是有人手工改过库：要么删商品忘了清账，要么误删了商品行。</p>
     *
     * <p>按商品聚合成一行而不是逐笔列出：一个被删的商品可能留着几万笔账，逐笔只会把同一个商品重复报满上限。
     * 值班要的只是「这件商品、多少笔账、最新一笔在哪」，据此决定清账还是补商品行。</p>
     */
    public List<OrphanLedger> findOrphanLedger(int limit) {
        return jdbcTemplate.query("""
                SELECT l.commodity_code AS commodity_code,
                       COUNT(*)         AS ledger_rows,
                       MAX(l.id)        AS last_id
                FROM stock_ledger l
                WHERE NOT EXISTS (SELECT 1 FROM stock_tbl s WHERE s.commodity_code = l.commodity_code)
                GROUP BY l.commodity_code
                ORDER BY l.commodity_code
                LIMIT ?""",
                (rs, rowNum) -> new OrphanLedger(rs.getString("commodity_code"), rs.getInt("ledger_rows"),
                        rs.getLong("last_id")),
                limit);
    }

    /**
     * 有库存但从未记账：新商品建了库存却没走开账语句，或者有人直接 INSERT 了 {@code stock_tbl}。
     */
    public List<MissingLedger> findMissingLedger(int limit) {
        return jdbcTemplate.query("""
                SELECT s.commodity_code AS commodity_code, s.count AS balance
                FROM stock_tbl s
                WHERE NOT EXISTS (SELECT 1 FROM stock_ledger l WHERE l.commodity_code = s.commodity_code)
                ORDER BY s.commodity_code
                LIMIT ?""",
                (rs, rowNum) -> new MissingLedger(rs.getString("commodity_code"), rs.getInt("balance")),
                limit);
    }
}
