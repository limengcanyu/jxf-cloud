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
     * 扣减库存（兼容 {@code GET /stock/deduct} 的老契约）。
     *
     * <p>这条路径没有幂等键：同一个请求重发会扣两次。新调用方请走带 {@code deductNo} 的
     * {@link #deduct(StockDeductRequest)}。</p>
     *
     * @param commodityCode 商品编码，必填
     * @param count         扣减数量，必须为正整数；参数用包装类型，缺参也走 service 校验
     * @throws com.spring.cloud.common.exception.ApiException 400 参数非法 / 404 商品不存在 / 409 库存不足
     */
    void deduct(String commodityCode, Integer count);

    /**
     * 扣减库存（幂等）。
     *
     * <p>同一 {@code deductNo} 重复调用只扣一次，第二次返回 {@code applied=false}。</p>
     *
     * @param request 请求体，不能为空；{@code deductNo}、{@code commodityCode} 必填
     * @throws com.spring.cloud.common.exception.ApiException 400 参数非法 / 404 商品不存在 / 409 库存不足
     */
    StockDeductResult deduct(StockDeductRequest request);

}
