package com.spring.cloud.order.service.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 下单请求幂等记录，唯一键 {@code request_no}。
 *
 * <p>{@code orderId} 在受理完成后回填；占号与回填之间隔着一次自增插入与一次 Feign 调用。</p>
 */
@Data
@Accessors(chain = true)
@TableName("order_request")
public class OrderRequest implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private String requestNo;

    private Integer orderId;

    private LocalDateTime createdAt;
}
