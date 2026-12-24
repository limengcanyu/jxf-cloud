package com.spring.cloud.stock.service.schema;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.stock.service.dto.StockSchemaView;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 结构体检端点：超卖兜底那三条 {@code CHECK} 在不在。
 *
 * <p>单独成类而不是塞进 {@code StockController}：那个类装的是扣减与余额的业务读口，
 * 体检与它们不同源（查的是 {@code information_schema}，不是库存数据），失败语义也不同
 * （查不动是 503，业务读口的 4xx 都带业务含义）。</p>
 *
 * <p>每次调用现查，不返回启动快照：刚照着 WARN 跑完 {@code ALTER} 的人应当立刻看到在位，
 * 不用等重启。见 {@code docs/design/stock-schema-check.md}。</p>
 */
@Slf4j
@RestController
@RequestMapping("stock")
public class StockSchemaController {

    private final StockSchemaCheck schemaCheck;

    public StockSchemaController(StockSchemaCheck schemaCheck) {
        this.schemaCheck = schemaCheck;
    }

    /** 三条约束逐条报在不在；缺的带可直接粘贴的 {@code ALTER}；查不动是 503，不给结论。 */
    @GetMapping(path = "/schema")
    public Result schema() {
        log.debug("StockSchemaController schema ......");
        StockSchemaView view = schemaCheck.check();
        return Result.builder().code(Result.SUCCESS_CODE).message("ok").data(view).build();
    }
}
