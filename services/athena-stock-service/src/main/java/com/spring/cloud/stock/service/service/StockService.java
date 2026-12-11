package com.spring.cloud.stock.service.service;

import com.spring.cloud.stock.service.dto.StockDeductRequest;
import com.spring.cloud.stock.service.dto.StockDeductResult;
import com.spring.cloud.stock.service.entity.Stock;
import com.baomidou.mybatisplus.spring.service.IService;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author rock
 * @since 2022-07-29
 */
public interface StockService extends IService<Stock> {

    /**
     * 扣减库存（幂等）。
     *
     * <p>同一 {@code deductNo} 重复调用只扣一次，第二次返回 {@code applied=false}。
     * 扣减必须带幂等键，没有「不带键、重发即重复扣」的入口。</p>
     *
     * @param request 请求体，不能为空；{@code deductNo}、{@code commodityCode} 必填
     * @throws com.spring.cloud.common.exception.ApiException 400 参数非法 / 404 商品不存在 / 409 库存不足
     */
    StockDeductResult deduct(StockDeductRequest request);

}
