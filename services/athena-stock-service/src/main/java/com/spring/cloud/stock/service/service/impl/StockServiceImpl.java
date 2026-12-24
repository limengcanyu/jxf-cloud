package com.spring.cloud.stock.service.service.impl;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.stock.service.dto.StockBalanceView;
import com.spring.cloud.stock.service.dto.StockDeductRequest;
import com.spring.cloud.stock.service.dto.StockDeductResult;
import com.spring.cloud.stock.service.dto.StockInboundRequest;
import com.spring.cloud.stock.service.dto.StockInboundResult;
import com.spring.cloud.stock.service.entity.Stock;
import com.spring.cloud.stock.service.entity.StockDeduct;
import com.spring.cloud.stock.service.entity.StockLedger;
import com.spring.cloud.stock.service.mapper.StockDeductMapper;
import com.spring.cloud.stock.service.mapper.StockLedgerMapper;
import com.spring.cloud.stock.service.mapper.StockMapper;
import com.spring.cloud.stock.service.metrics.StockDeductAppliedMetrics;
import com.spring.cloud.stock.service.metrics.StockDeductRejectionMetrics;
import com.spring.cloud.stock.service.service.StockService;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.Optional;
import java.time.ZoneId;
import java.util.Objects;

/**
 * 库存服务实现。
 *
 * <p>扣减从「查出来减一遍再 updateById」改成一条带条件的 UPDATE：并发下前者会丢更新
 * （两个请求都读到 10，各自写回 4），后者由数据库行锁串行化，库存只会减到 0，不会为负。</p>
 *
 * <p>幂等走「先插记录再扣减」：{@code stock_deduct.uk_deduct_no} 是唯一键，插入成功才继续扣，
 * 撞键说明这次请求之前已经扣过。唯一键比「先查有没有、没有再插」可靠——后者在并发下两个请求
 * 会同时查到「没有」。</p>
 *
 * @author rock
 * @since 2022-07-29
 */
@Slf4j
@Service
public class StockServiceImpl extends ServiceImpl<StockMapper, Stock> implements StockService {

    /**
     * 商品编码的业务长度上限（列是 255，业务上按 64 收口）。
     */
    private static final int MAX_COMMODITY_CODE_LENGTH = 64;

    /**
     * 幂等键长度，与 {@code stock_deduct.deduct_no} 一致。
     */
    private static final int MAX_DEDUCT_NO_LENGTH = 64;

    /**
     * 单次扣减上限，防手滑多打一个零。
     */
    private static final int MAX_DEDUCT = 1_000_000;

    /**
     * 单次入库上限。数值与扣减相同但含义不同（一次最多补多少 vs 一次最多扣多少），各留各的常量。
     */
    private static final int MAX_INBOUND = 1_000_000;

    /**
     * 补货单号长度，与 {@code stock_ledger.ref_no} 的列宽一致（前缀另算，见 {@link StockLedger#INBOUND_PREFIX}）。
     */
    private static final int MAX_INBOUND_NO_LENGTH = 64;

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @Autowired
    private StockMapper stockMapper;

    @Autowired
    private StockDeductMapper stockDeductMapper;

    @Autowired
    private StockLedgerMapper stockLedgerMapper;

    @Autowired
    private StockDeductRejectionMetrics rejectionMetrics;

    @Autowired
    private StockDeductAppliedMetrics appliedMetrics;

    /**
     * 入库的写路径在另一个 bean 上：撞唯一键要靠事务回滚，自调用拿不到代理。
     */
    @Autowired
    private StockInboundWriter inboundWriter;

    @Transactional(rollbackFor = Exception.class)
    @Override
    public StockDeductResult deduct(StockDeductRequest request) {
        if (request == null) {
            reject(StockDeductRejectionMetrics.INVALID_BODY, "请求体不能为空");
        }
        String deductNo = requireText(request.deductNo(), "deductNo", MAX_DEDUCT_NO_LENGTH,
                StockDeductRejectionMetrics.INVALID_DEDUCT_NO);
        String code = requireText(request.commodityCode(), "commodityCode", MAX_COMMODITY_CODE_LENGTH,
                StockDeductRejectionMetrics.INVALID_COMMODITY_CODE);
        Integer count = request.count();
        if (count == null || count < 1) {
            reject(StockDeductRejectionMetrics.INVALID_COUNT, "count 必须是正整数");
        }
        if (count > MAX_DEDUCT) {
            reject(StockDeductRejectionMetrics.INVALID_COUNT, "count 不能超过 " + MAX_DEDUCT);
        }

        // 保留 Seata 演示分支：扣减中途抛异常，用来观察分布式事务的撤销
        if (code.equals("product-2")) {
            throw new RuntimeException("异常: 模拟业务异常: stock branch exception");
        }

        if (!claim(deductNo, code, count)) {
            // 撞唯一键：这次请求之前已经扣过。只有商品与数量都对得上才算「同一笔」——
            // 键里装的是另一笔时，拿上次那条当答案是假重放（见 stock-deduct-payload.md）
            StockDeduct recorded = findByDeductNo(deductNo);
            if (!Objects.equals(recorded.getCommodityCode(), code)
                    || !Objects.equals(recorded.getCount(), count)) {
                reject(HttpStatus.CONFLICT, StockDeductRejectionMetrics.DEDUCT_NO_REUSED,
                        "同一个 deductNo 之前扣的是另一笔（商品或数量不同），请换一个 deductNo");
            }
            log.info("扣减幂等命中，未改动：deductNo={}, commodityCode={}, count={}",
                    deductNo, recorded.getCommodityCode(), recorded.getCount());
            appliedMetrics.record(StockDeductAppliedMetrics.SKIPPED);
            return new StockDeductResult(deductNo, recorded.getCommodityCode(), recorded.getCount(),
                    remaining(recorded.getCommodityCode()), false);
        }

        if (stockMapper.deduct(code, count) == 0) {
            Integer current = stockMapper.selectCountByCommodityCode(code);
            if (current == null) {
                reject(HttpStatus.NOT_FOUND, StockDeductRejectionMetrics.NOT_FOUND, "商品不存在: " + code);
            }
            reject(HttpStatus.CONFLICT, StockDeductRejectionMetrics.INSUFFICIENT,
                    "库存不足，当前 " + current + "，需要 " + count);
        }
        // 先读回余额再记账：deduct 的 UPDATE 还持着行锁，这一读必然是本事务写后的值，
        // 别的事务进不来，balance_after 的链不会写交错（见 stock-ledger.md 第 4 节）
        int balanceAfter = remaining(code);
        recordLedger(code, deductNo, count, balanceAfter);
        appliedMetrics.record(StockDeductAppliedMetrics.APPLIED);
        return new StockDeductResult(deductNo, code, count, balanceAfter, true);
    }

    @Override
    public StockInboundResult inbound(StockInboundRequest request) {
        if (request == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "请求体不能为空");
        }
        String inboundNo = requireInboundText(request.inboundNo(), "inboundNo", MAX_INBOUND_NO_LENGTH);
        if (inboundNo.startsWith(StockLedger.OPENING_PREFIX)) {
            // 开账是历史动作，不该借补货的接口再做一次；前缀已经加了一层，这里只是把明显写错的号挡住
            throw new ApiException(HttpStatus.BAD_REQUEST, "inboundNo 不能以 " + StockLedger.OPENING_PREFIX
                    + " 开头（那是开账的号段），补货请换一个单号");
        }
        String code = requireInboundText(request.commodityCode(), "commodityCode", MAX_COMMODITY_CODE_LENGTH);
        Integer count = request.count();
        if (count == null || count < 1) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "count 必须是正整数");
        }
        if (count > MAX_INBOUND) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "count 不能超过 " + MAX_INBOUND);
        }

        // 快路径：账本就是幂等键，先看这个号有没有入过
        String refNo = StockLedger.INBOUND_PREFIX + inboundNo;
        Optional<StockLedger> recorded = findByRefNo(refNo);
        if (recorded.isPresent()) {
            return replayInbound(recorded.get(), inboundNo, code, count);
        }
        try {
            StockLedger ledger = inboundWriter.write(code, refNo, count);
            return new StockInboundResult(inboundNo, code, count, ledger.getBalanceAfter(), true);
        } catch (DuplicateKeyException e) {
            // 并发同号：写路径那个事务已整体回滚（余额也回去了），回到快路径再判一次
            log.info("入库撞唯一键，按重放处理：refNo={}", refNo);
            return replayInbound(findByRefNo(refNo).orElseThrow(
                    () -> new IllegalStateException("入库撞唯一键却查不到账本行：" + refNo)), inboundNo, code, count);
        }
    }

    /**
     * 这个 {@code inboundNo} 之前入过：商品与数量都对得上才算重发，否则是单号被换了参数。
     *
     * <p>{@code balanceAfter} 给当前余额而不是账本里那笔的快照：重发的人想知道的是「现在多少」。</p>
     */
    private StockInboundResult replayInbound(StockLedger recorded, String inboundNo, String code, int count) {
        Integer delta = recorded.getDelta();
        if (!Objects.equals(recorded.getCommodityCode(), code) || delta == null || delta != count) {
            throw new ApiException(HttpStatus.CONFLICT,
                    "同一个 inboundNo 之前入的是另一笔（商品或数量不同），请换一个 inboundNo");
        }
        log.info("入库幂等命中，未改动：inboundNo={}, commodityCode={}, count={}", inboundNo, code, count);
        Integer balance = stockMapper.selectCountByCommodityCode(code);
        return new StockInboundResult(inboundNo, code, count,
                balance == null ? recorded.getBalanceAfter() : balance, false);
    }

    /**
     * 按 {@code (IN, ref_no)} 找那一笔入库账。{@code uk_kind_ref} 保证最多一行。
     */
    private Optional<StockLedger> findByRefNo(String refNo) {
        return Optional.ofNullable(stockLedgerMapper.selectOne(new QueryWrapper<StockLedger>()
                .eq("kind", StockLedger.IN)
                .eq("ref_no", refNo)));
    }

    /**
     * 入库入参校验。**不复用扣减的 {@code requireText}**：那个每拒一次都要记
     * {@code athena_stock_deduct_rejected_total}，入库的 400 记进去会让扣减的拒绝原因看板变脏。
     */
    private String requireInboundText(String value, String field, int maxLength) {
        if (!StringUtils.hasText(value)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, field + " 不能为空");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new ApiException(HttpStatus.BAD_REQUEST, field + " 最长 " + maxLength + " 个字符");
        }
        return trimmed;
    }

    @Override
    public StockBalanceView balance(String commodityCode) {
        // 读口复用扣减的入参口径，但不计拒绝原因：客服查一个不存在的商品不是扣减被拒
        if (!StringUtils.hasText(commodityCode)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "commodityCode 不能为空");
        }
        String code = commodityCode.trim();
        if (code.length() > MAX_COMMODITY_CODE_LENGTH) {
            throw new ApiException(HttpStatus.BAD_REQUEST,
                    "commodityCode 最长 " + MAX_COMMODITY_CODE_LENGTH + " 个字符");
        }
        Integer count = stockMapper.selectCountByCommodityCode(code);
        if (count == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "商品不存在: " + code);
        }

        // 与对账第一条同口径：取账本最新一笔的快照，不是 SUM(delta)。账链断了求和会把它抹平
        StockLedger latest = stockLedgerMapper.selectOne(new QueryWrapper<StockLedger>()
                .eq("commodity_code", code)
                .orderByDesc("id")
                .last("LIMIT 1"));
        Integer ledgerBalance = latest == null ? null : latest.getBalanceAfter();
        boolean consistent = ledgerBalance != null && ledgerBalance.intValue() == count.intValue();
        if (!consistent) {
            // 只记一笔 WARN：没有账本（开账前存量）与瞬时不一致都落在这里，判定权在对账任务
            log.warn("库存读数与账本不是同一数：commodityCode={}, count={}, ledgerBalance={}",
                    code, count, ledgerBalance);
        }
        return new StockBalanceView(code, count, ledgerBalance, consistent,
                latest == null ? null : latest.getId(),
                latest == null ? null : latest.getCreatedAt());
    }

    /**
     * 记一笔出库账。同事务：扣减成功但记账失败就让整笔回滚，宁可让调用方重试——
     * 只扣不记会立刻让账本与余额分叉，而且分叉之前没人会发现。
     *
     * <p>{@code ref_no} 用 {@code deductNo}：幂等键就是「这一笔」的唯一标识，
     * 对账时 {@code stock_deduct} 与 {@code stock_ledger} 能直接 join。</p>
     */
    private void recordLedger(String commodityCode, String deductNo, int count, int balanceAfter) {
        stockLedgerMapper.insert(new StockLedger()
                .setCommodityCode(commodityCode)
                .setKind(StockLedger.OUT)
                .setDelta(-count)
                .setBalanceAfter(balanceAfter)
                .setRefNo(deductNo)
                .setCreatedAt(LocalDateTime.now(ZONE)));
    }

    /**
     * 抢占幂等键：插入成功返回 true；撞唯一键返回 false。
     *
     * <p>后续抛 404 / 409 时事务会连同这条记录一起回滚——库存不足不是「已经扣过」，
     * 补货后同一个 {@code deductNo} 应该还能重试。</p>
     */
    private boolean claim(String deductNo, String commodityCode, int count) {
        try {
            stockDeductMapper.insert(new StockDeduct()
                    .setDeductNo(deductNo)
                    .setCommodityCode(commodityCode)
                    .setCount(count)
                    .setCreatedAt(LocalDateTime.now(ZONE)));
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    private StockDeduct findByDeductNo(String deductNo) {
        StockDeduct recorded = stockDeductMapper.selectOne(new QueryWrapper<StockDeduct>()
                .eq("deduct_no", deductNo));
        if (recorded == null) {
            throw new IllegalStateException("幂等记录标记重复却查不到：" + deductNo);
        }
        return recorded;
    }

    private int remaining(String commodityCode) {
        Integer count = stockMapper.selectCountByCommodityCode(commodityCode);
        return count == null ? 0 : count;
    }

    private String requireText(String value, String field, int maxLength, String reason) {
        if (!StringUtils.hasText(value)) {
            reject(reason, field + " 不能为空");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            reject(reason, field + " 最长 " + maxLength + " 个字符");
        }
        return trimmed;
    }

    /**
     * 记一次 400 并抛出。reason 是闭集常量，不要传异常文案。
     */
    private void reject(String reason, String message) {
        reject(HttpStatus.BAD_REQUEST, reason, message);
    }

    /**
     * 先计数再抛：计数放在抛出点，调用方即使改了状态码也不会漏记。
     */
    private void reject(HttpStatus status, String reason, String message) {
        rejectionMetrics.record(reason);
        throw new ApiException(status, message);
    }
}
