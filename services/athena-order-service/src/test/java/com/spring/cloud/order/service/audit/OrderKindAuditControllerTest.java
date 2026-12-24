package com.spring.cloud.order.service.audit;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.order.service.dto.OrderKindAuditView;
import com.spring.cloud.order.service.dto.OrderKindAuditView.Dirty;
import java.time.ZonedDateTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 端点的形状：{@code Result} 三段、{@code data} 就是体检视图本身。
 *
 * <p>不起 Spring：这里验的是「控制器有没有把结果原样放进 {@code data}」，
 * 真实 SQL 行为在 {@link OrderKindAuditTest} 里用真库验过。</p>
 */
class OrderKindAuditControllerTest {

    private final OrderKindAudit audit = mock(OrderKindAudit.class);

    private final OrderKindAuditController controller = new OrderKindAuditController(audit);

    @Test
    @DisplayName("查得动：200 + code=0，data 是体检视图原样")
    void wrapsView() {
        OrderKindAuditView view = new OrderKindAuditView(false,
                List.of(new Dirty("stock", 3L), new Dirty("股票", 1L)), 12, ZonedDateTime.now());
        when(audit.audit()).thenReturn(view);

        Result result = controller.kindAudit();

        assertEquals(Result.SUCCESS_CODE, result.getCode());
        assertSame(view, result.getData());
        verify(audit).audit();
    }

    @Test
    @DisplayName("查不动：异常往上抛，交给统一异常处理变成 503 的 Result 错误体")
    void propagatesDownstreamFailure() {
        when(audit.audit()).thenThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "查不动，没有结论"));

        ApiException e = assertThrows(ApiException.class, controller::kindAudit);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.getStatus());
    }
}
