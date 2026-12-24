package com.spring.cloud.order.service.audit;

import com.spring.cloud.common.dto.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 订单「腿」体检端点：只读、随时可查，结论与启动日志说同一件事。
 *
 * <p>要跑 {@code ALTER TABLE ... ADD CONSTRAINT} 之前先看这个：有脏行就加不上，
 * 而那条 {@code ALTER} 只会报「被违反」，不说几行、什么值。</p>
 */
@Slf4j
@RestController
@RequestMapping("order")
public class OrderKindAuditController {

    private final OrderKindAudit audit;

    public OrderKindAuditController(OrderKindAudit audit) {
        this.audit = audit;
    }

    /**
     * 整张表里有多少行 {@code kind} 判不了。
     *
     * @return 200 结论（{@code clean} / {@code dirty[{kind,rows}]} / {@code nullRows}）/ 503 查不动
     */
    @GetMapping(path = "/kind-audit")
    public Result kindAudit() {
        log.debug("OrderKindAuditController kindAudit ......");
        return Result.builder().code(Result.SUCCESS_CODE).message("ok")
                .data(audit.audit()).build();
    }
}
