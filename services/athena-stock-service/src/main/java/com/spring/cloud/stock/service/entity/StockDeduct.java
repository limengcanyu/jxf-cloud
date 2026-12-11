package com.spring.cloud.stock.service.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 库存扣减幂等记录，唯一键 {@code deduct_no}。
 */
@Data
@Accessors(chain = true)
@TableName("stock_deduct")
public class StockDeduct implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private String deductNo;

    private String commodityCode;

    private Integer count;

    private LocalDateTime createdAt;
}
