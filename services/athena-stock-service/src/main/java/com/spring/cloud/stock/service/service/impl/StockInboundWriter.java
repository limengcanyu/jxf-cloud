package com.spring.cloud.stock.service.service.impl;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.stock.service.entity.StockLedger;
import com.spring.cloud.stock.service.mapper.StockLedgerMapper;
import com.spring.cloud.stock.service.mapper.StockMapper;
import java.time.LocalDateTime;
import java.time.ZoneId;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 入库的写路径：加库存、读回余额、记一笔 {@code IN} 账，三件事一个事务。
 *
 * <p><b>为什么单独一个 bean</b>：拿账本的 {@code uk_kind_ref} 当幂等键，就只能在 {@code UPDATE}
 * 之后才知道 {@code balance_after}，于是顺序必然是「先改数、再记账」。并发同号时第二个请求会撞唯一键，
 * 靠事务整体回滚（余额一起回去）再回落快路径。这条回落成立的前提是——撞键之后余额真的没了。
 * 而</p>
 *
 * <ol>
 *   <li>在同一个 {@code @Transactional} 方法里 {@code catch} 掉 {@code DuplicateKeyException}：
 *       事务已被标记 rollback-only，方法返回了也会在提交时炸；</li>
 *   <li>拆成同类私有方法：自调用不过代理，{@code @Transactional} 不生效，
 *       {@code UPDATE} 会在没有事务的情况下先落盘，撞键后余额回不去。</li>
 * </ol>
 *
 * <p>所以这个类只做写、不做判断，判断全部在 {@link StockServiceImpl#inbound} 里
 * （见 {@code docs/design/stock-inbound.md} 第 5 节）。</p>
 *
 * @author rock
 * @since 2026-12-24
 */
@Slf4j
@Component
public class StockInboundWriter {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final StockMapper stockMapper;

    private final StockLedgerMapper stockLedgerMapper;

    public StockInboundWriter(StockMapper stockMapper, StockLedgerMapper stockLedgerMapper) {
        this.stockMapper = stockMapper;
        this.stockLedgerMapper = stockLedgerMapper;
    }

    /**
     * 加库存并记一笔入库账。
     *
     * @param commodityCode 商品编码，由调用方校验过
     * @param refNo         账本的 {@code ref_no}，带 {@code inbound-} 前缀
     * @param count         入库数量，≥1
     * @return 写进去的那一笔账（含 {@code balance_after}）
     * @throws ApiException 404 商品不存在——整个事务不会有任何改动
     */
    @Transactional(rollbackFor = Exception.class)
    public StockLedger write(String commodityCode, String refNo, int count) {
        if (stockMapper.inbound(commodityCode, count) == 0) {
            // 补货不建商品行：商品主数据不归库存服务，凭空多出一个商品比 404 危险
            throw new ApiException(HttpStatus.NOT_FOUND, "商品不存在: " + commodityCode);
        }
        // UPDATE 还持着行锁，这一读必然是本事务写后的值，账链不会被别的写交错
        Integer balance = stockMapper.selectCountByCommodityCode(commodityCode);
        int balanceAfter = balance == null ? 0 : balance;
        StockLedger ledger = new StockLedger()
                .setCommodityCode(commodityCode)
                .setKind(StockLedger.IN)
                .setDelta(count)
                .setBalanceAfter(balanceAfter)
                .setRefNo(refNo)
                .setCreatedAt(LocalDateTime.now(ZONE));
        stockLedgerMapper.insert(ledger);
        log.info("补货入库：commodityCode={}, refNo={}, count={}, balanceAfter={}",
                commodityCode, refNo, count, balanceAfter);
        return ledger;
    }
}
