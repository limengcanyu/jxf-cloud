package com.spring.cloud.stock.service.service;

import com.spring.cloud.stock.service.dto.StockBalanceView;
import com.spring.cloud.stock.service.dto.StockDeductRequest;
import com.spring.cloud.stock.service.dto.StockDeductResult;
import com.spring.cloud.stock.service.dto.StockInboundRequest;
import com.spring.cloud.stock.service.dto.StockAdjustRequest;
import com.spring.cloud.stock.service.dto.StockAdjustResult;
import com.spring.cloud.stock.service.dto.StockInboundResult;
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

    /**
     * 单商品库存读数：现货数与账本最新 {@code balance_after} 一起给，附是否一致。
     *
     * <p>只读、不加锁：{@code count} 与 {@code ledgerBalance} 是两条查询，并发扣减夹在中间时
     * 会返回 {@code consistent=false}，那是真实瞬时状态而不是故障（见
     * {@code docs/design/stock-balance-query.md} 第 5 节）。</p>
     *
     * @param commodityCode 商品编码，必填，最长 64 个字符
     * @throws com.spring.cloud.common.exception.ApiException 400 参数非法 / 404 商品不存在
     */
    StockBalanceView balance(String commodityCode);

    /**
     * 补货入库（幂等）。
     *
     * <p>同一个 {@code inboundNo} 重复调用只加一次，第二次返回 {@code applied=false}；
     * 换数量或换商品是 409。入库写的账与扣减同一个账本，{@code kind=IN}、{@code delta} 为正。</p>
     *
     * @param request 请求体，不能为空；{@code inboundNo}、{@code commodityCode} 必填
     * @throws com.spring.cloud.common.exception.ApiException 400 参数非法 / 404 商品不存在 / 409 单号被换过
     */
    StockInboundResult inbound(StockInboundRequest request);

    /**
     * 人工调整（幂等）：按盘点出来的实际数把库存置过去，差额记一笔 {@code ADJUST} 账。
     *
     * <p>盘点数与账面一样时不写任何行（{@code delta=0} 既不该进账本，也过不了
     * {@code chk_ledger_delta}），返回 {@code applied=false}；同一 {@code adjustNo} 重发返回首次结果。</p>
     *
     * @param request 请求体，不能为空；{@code adjustNo}、{@code commodityCode}、{@code reason}、
     *                {@code operator} 必填
     * @throws com.spring.cloud.common.exception.ApiException 400 参数非法 / 404 商品不存在 / 409 单号被换过
     */
    StockAdjustResult adjust(StockAdjustRequest request);

}
