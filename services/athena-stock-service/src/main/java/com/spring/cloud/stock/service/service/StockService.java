package com.spring.cloud.stock.service.service;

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
     * 扣减库存。
     *
     * @param commodityCode 商品编码，必填
     * @param count         扣减数量，必须为正整数；参数用包装类型，缺参也走 service 校验
     * @throws com.spring.cloud.common.exception.ApiException 400 参数非法 / 404 商品不存在 / 409 库存不足
     */
    void deduct(String commodityCode, Integer count);

}
