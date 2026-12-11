package com.spring.cloud.stock.service.service.impl;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.stock.service.dto.StockDeductRequest;
import com.spring.cloud.stock.service.dto.StockDeductResult;
import com.spring.cloud.stock.service.entity.Stock;
import com.spring.cloud.stock.service.entity.StockDeduct;
import com.spring.cloud.stock.service.mapper.StockDeductMapper;
import com.spring.cloud.stock.service.mapper.StockMapper;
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
import java.time.ZoneId;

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

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @Autowired
    private StockMapper stockMapper;

    @Autowired
    private StockDeductMapper stockDeductMapper;

    /**
     * 老路径：没有幂等键，重发会重复扣减。
     */
    @Transactional(rollbackFor = Exception.class)
    @Override
    public void deduct(String commodityCode, Integer count) {
        apply(commodityCode, count, null);
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public StockDeductResult deduct(StockDeductRequest request) {
        if (request == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "请求体不能为空");
        }
        return apply(request.commodityCode(), request.count(),
                requireText(request.deductNo(), "deductNo", MAX_DEDUCT_NO_LENGTH));
    }

    private StockDeductResult apply(String commodityCode, Integer count, String deductNo) {
        String code = requireText(commodityCode, "commodityCode", MAX_COMMODITY_CODE_LENGTH);
        if (count == null || count < 1) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "count 必须是正整数");
        }
        if (count > MAX_DEDUCT) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "count 不能超过 " + MAX_DEDUCT);
        }

        // 保留 Seata 演示分支：扣减中途抛异常，用来观察分布式事务的撤销
        if (code.equals("product-2")) {
            throw new RuntimeException("异常: 模拟业务异常: stock branch exception");
        }

        if (deductNo != null && !claim(deductNo, code, count)) {
            // 撞唯一键：这次请求之前已经扣过，返回上次的记录，库存一动不动
            StockDeduct recorded = findByDeductNo(deductNo);
            log.info("扣减幂等命中，未改动：deductNo={}, commodityCode={}, count={}",
                    deductNo, recorded.getCommodityCode(), recorded.getCount());
            return new StockDeductResult(deductNo, recorded.getCommodityCode(), recorded.getCount(),
                    remaining(recorded.getCommodityCode()), false);
        }

        if (stockMapper.deduct(code, count) == 0) {
            Integer current = stockMapper.selectCountByCommodityCode(code);
            if (current == null) {
                throw new ApiException(HttpStatus.NOT_FOUND, "商品不存在: " + code);
            }
            throw new ApiException(HttpStatus.CONFLICT, "库存不足，当前 " + current + "，需要 " + count);
        }
        return new StockDeductResult(deductNo, code, count, remaining(code), true);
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

    private String requireText(String value, String field, int maxLength) {
        if (!StringUtils.hasText(value)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, field + " 不能为空");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new ApiException(HttpStatus.BAD_REQUEST, field + " 最长 " + maxLength + " 个字符");
        }
        return trimmed;
    }
}
