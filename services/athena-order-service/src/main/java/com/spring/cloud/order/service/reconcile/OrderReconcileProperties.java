package com.spring.cloud.order.service.reconcile;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 订单侧履约对账配置，前缀 {@code athena.order.reconcile}。
 */
@Data
@ConfigurationProperties(prefix = "athena.order.reconcile")
public class OrderReconcileProperties {

    /**
     * 是否启用定时对账。默认关闭：对账要调库存服务，不该在开发环境里每隔一会儿打一次。
     * 端点 {@code GET /order/reconciler} 不受这个开关影响。
     */
    private boolean enabled = false;

    /**
     * 定时对账间隔。
     */
    private Duration interval = Duration.ofHours(24);

    /**
     * 一轮扫多少笔订单（按 id 倒序）。这是「最近这批单」，不是全历史。
     */
    private int limit = 500;

    /**
     * 单次向库存服务问多少个号，与库存侧 {@code POST /stock/deduct/query} 的上限一致（200）。
     */
    private int batchSize = 200;

    /**
     * 每类明细最多返回几条，防止一次把整页都倒出来。
     */
    private int maxMismatch = 20;
}
