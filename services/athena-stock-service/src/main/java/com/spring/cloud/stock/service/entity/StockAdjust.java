package com.spring.cloud.stock.service.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.io.Serializable;
import java.time.LocalDateTime;
import lombok.Data;
import lombok.experimental.Accessors;

/**
 * 库存人工调整凭据：一次盘点一行。
 *
 * <p>账本只记「差了多少」，记不下「谁改的、为什么改」，所以这一笔记在本表。
 * {@code adjustNo} 是幂等键，{@code balanceBefore}/{@code balanceAfter} 一起留——
 * 事后看这一笔不用回放整条账链也能读懂（与 {@code point_adjust} 同族）。</p>
 *
 * <p>设计见 {@code docs/design/stock-adjust.md}。</p>
 *
 * @author rock
 * @since 2026-12-24
 */
@Data
@Accessors(chain = true)
@TableName("stock_adjust")
public class StockAdjust implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private String adjustNo;

    private String commodityCode;

    /**
     * 盘点出来的实际数，调整后就是库存。
     */
    private Integer targetCount;

    /**
     * 本次变动，非 0（{@code chk_ledger_delta} 对 {@code ADJUST} 的要求）。
     */
    private Integer delta;

    private Integer balanceBefore;

    private Integer balanceAfter;

    private String reason;

    private String operator;

    private LocalDateTime createdAt;
}
