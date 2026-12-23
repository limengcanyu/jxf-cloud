package com.spring.cloud.stock.service.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 库存账本：一笔变动一行，唯一键 {@code (kind, ref_no)}。
 *
 * <p>{@code balanceAfter} 是变动后的余额快照，不是冗余——有了它才能验「账链」
 * （相邻两笔的差等于本笔 {@code delta}），也才能在不知道期初的情况下判断账实是否相符。</p>
 *
 * <p>设计见 {@code docs/design/stock-ledger.md}。</p>
 */
@Data
@Accessors(chain = true)
@TableName("stock_ledger")
public class StockLedger implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 入库（含开账期初）。
     */
    public static final String IN = "IN";

    /**
     * 出库：库存扣减，{@code delta} 为负。
     */
    public static final String OUT = "OUT";

    /**
     * 调整：人工纠正，{@code delta} 可正可负。
     */
    public static final String ADJUST = "ADJUST";

    /**
     * 开账期初的 {@code ref_no} 前缀，与真实单据区分。
     */
    public static final String OPENING_PREFIX = "opening-";

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private String commodityCode;

    private String kind;

    private Integer delta;

    private Integer balanceAfter;

    private String refNo;

    private LocalDateTime createdAt;
}
