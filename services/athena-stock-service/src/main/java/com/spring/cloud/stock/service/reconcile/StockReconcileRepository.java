package com.spring.cloud.stock.service.reconcile;

import com.spring.cloud.stock.service.reconcile.StockReconcileReport.AdjustMismatch;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.AdjustWithoutLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.BalanceMismatch;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.BrokenLink;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.DeductWithoutLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.MissingLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.OrphanAdjustLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.OrphanLedger;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 对账查询。八条都是整表聚合，一条 SQL 拿全，而不是「先查所有商品再逐个 SUM」的 N+1。
 *
 * <p>SQL 与 {@code docs/design/stock-ledger.md} 第 5 节逐条对应，改一处要同步改文档；
 * 后三条（调整凭据 ↔ 账本）另见 {@code docs/design/stock-adjust-ledger-recon.md} 第 4 节。</p>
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

    /**
     * 调整凭据有、账本里没有 {@code adjust-<adjustNo>} 那一笔。
     *
     * <p>下界取账本自身最早一行的 {@code created_at}，不读归档配置：归档只删旧行、不改时间，
     * 删完这个下界自然往后走，两处口径不会漂（见 {@code stock-adjust-ledger-recon.md} 第 3 节）。</p>
     *
     * <p>账本被清空时 {@code ledger_from} 是 {@code NULL}，{@code a.created_at >= NULL} 求值为
     * {@code NULL}、一行都不返回——**这是刻意的**，别「贴心」地补上 {@code IS NULL OR}：
     * 账本一行都没有时报「所有凭据都没账」，只会把真正的问题（账本被清过）埋掉。</p>
     */
    public List<AdjustWithoutLedger> findAdjustsWithoutLedger(int limit) {
        return jdbcTemplate.query("""
                SELECT a.adjust_no AS adjust_no, a.commodity_code AS commodity_code,
                       a.delta AS delta, a.created_at AS created_at
                FROM stock_adjust a
                JOIN (SELECT MIN(created_at) AS ledger_from FROM stock_ledger) w
                WHERE a.created_at >= w.ledger_from
                  AND NOT EXISTS (SELECT 1 FROM stock_ledger l
                                  WHERE l.kind = 'ADJUST'
                                    AND l.ref_no = CONCAT('adjust-', a.adjust_no))
                ORDER BY a.id
                LIMIT ?""",
                (rs, rowNum) -> new AdjustWithoutLedger(rs.getString("adjust_no"),
                        rs.getString("commodity_code"), rs.getInt("delta"),
                        rs.getObject("created_at", LocalDateTime.class)),
                limit);
    }

    /**
     * 账本有 {@code ADJUST} 行、凭据表里找不到它。
     *
     * <p>不设下界：凭据窗口（365d）比账本（180d）长，账本行还在时凭据必然还在。把
     * {@code adjust-archive.retention} 调到比账本窗口短会让这条开始误报，那是配置错误。</p>
     *
     * <p>{@code ref_no} 不带 {@code adjust-} 前缀的 {@code ADJUST} 行也会被报出来——{@code ADJUST}
     * 只可能来自人工调整，前缀不符意味着那一行来路不明。</p>
     */
    public List<OrphanAdjustLedger> findOrphanAdjustLedger(int limit) {
        return jdbcTemplate.query("""
                SELECT l.ref_no AS ref_no, l.commodity_code AS commodity_code,
                       l.id AS id, l.created_at AS created_at
                FROM stock_ledger l
                WHERE l.kind = 'ADJUST'
                  AND NOT EXISTS (SELECT 1 FROM stock_adjust a
                                  WHERE CONCAT('adjust-', a.adjust_no) = l.ref_no)
                ORDER BY l.id
                LIMIT ?""",
                (rs, rowNum) -> new OrphanAdjustLedger(rs.getString("ref_no"), rs.getString("commodity_code"),
                        rs.getLong("id"), rs.getObject("created_at", LocalDateTime.class)),
                limit);
    }

    /**
     * 凭据与账本配对上了，但商品 / delta / balance_after 有一项不一样。
     *
     * <p>三项全比。不比 {@code balance_before}（账本没这一列）、不比 {@code created_at}
     * （同一事务写入，毫秒精度与列默认值都可能差一档，比它只是噪音）。</p>
     */
    public List<AdjustMismatch> findAdjustMismatches(int limit) {
        return jdbcTemplate.query("""
                SELECT a.adjust_no AS adjust_no,
                       a.commodity_code AS adjust_commodity,
                       l.commodity_code AS ledger_commodity,
                       a.delta AS adjust_delta,
                       l.delta AS ledger_delta,
                       a.balance_after AS adjust_balance,
                       l.balance_after AS ledger_balance
                FROM stock_adjust a
                JOIN stock_ledger l
                  ON l.kind = 'ADJUST'
                 AND l.ref_no = CONCAT('adjust-', a.adjust_no)
                WHERE a.commodity_code <> l.commodity_code
                   OR a.delta <> l.delta
                   OR a.balance_after <> l.balance_after
                ORDER BY a.id
                LIMIT ?""",
                (rs, rowNum) -> new AdjustMismatch(rs.getString("adjust_no"),
                        rs.getString("adjust_commodity"), rs.getString("ledger_commodity"),
                        rs.getInt("adjust_delta"), rs.getInt("ledger_delta"),
                        rs.getInt("adjust_balance"), rs.getInt("ledger_balance")),
                limit);
    }
}
