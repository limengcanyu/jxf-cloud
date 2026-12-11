package com.spring.cloud.stock.service.service.impl;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.stock.service.entity.Stock;
import com.spring.cloud.stock.service.mapper.StockMapper;
import com.spring.cloud.stock.service.service.StockService;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * 库存服务实现。
 *
 * <p>扣减从「查出来减一遍再 updateById」改成一条带条件的 UPDATE：并发下前者会丢更新
 * （两个请求都读到 10，各自写回 4），后者由数据库行锁串行化，库存只会减到 0，不会为负。</p>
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

    @Autowired
    private StockMapper stockMapper;

    /**
     * 校验顺序固定为「参数 → 演示分支 → 扣减」：参数错直接 400，不去碰数据库。
     */
    @Transactional(rollbackFor = Exception.class)
    @Override
    public void deduct(String commodityCode, Integer count) {
        if (!StringUtils.hasText(commodityCode)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "commodityCode 不能为空");
        }
        String code = commodityCode.trim();
        if (code.length() > MAX_COMMODITY_CODE_LENGTH) {
            throw new ApiException(HttpStatus.BAD_REQUEST,
                    "commodityCode 最长 " + MAX_COMMODITY_CODE_LENGTH + " 个字符");
        }
        if (count == null || count < 1) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "count 必须是正整数");
        }

        // 保留 Seata 演示分支：扣减中途抛异常，用来观察分布式事务的撤销
        if (code.equals("product-2")) {
            throw new RuntimeException("异常: 模拟业务异常: stock branch exception");
        }

        if (stockMapper.deduct(code, count) == 1) {
            return;
        }
        Integer current = stockMapper.selectCountByCommodityCode(code);
        if (current == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "商品不存在: " + code);
        }
        throw new ApiException(HttpStatus.CONFLICT, "库存不足，当前 " + current + "，需要 " + count);
    }
}
