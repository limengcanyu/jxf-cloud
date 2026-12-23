package com.spring.cloud.order.service.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * <p>
 *
 * </p>
 *
 * @author rock
 * @since 2022-07-29
 */
@Data
@Accessors(chain = true)
@TableName("order_tbl")
public class Order implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Integer id;

    private String userId;

    private String commodityCode;

    private Integer count;

    private BigDecimal money;

    /**
     * 这笔单走的是哪条腿：{@code STOCK} 扣库存、{@code POINT} 走积分。
     *
     * <p>加列之前的历史单是 {@code null}——订单侧履约对账不判定这种单，只报个数
     * （商品码与积分码都是普通字符串，从数据反推不出来，见 order-fulfillment-reconcile.md 第 3 节）。</p>
     */
    private String kind;


}
