package com.spring.cloud.stock.service.schema;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.stock.service.dto.StockSchemaView;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 端点只有两件职责：把体检结论原样交出去，查不动的 503 原样抛（不能悄悄变成「都在」）。
 *
 * <p>用 Mockito 不启 Spring：真库那条路 {@code StockSchemaCheckTest} 已经走过。</p>
 */
class StockSchemaControllerTest {

    @Test
    @DisplayName("体检结论原样交出去：allPresent=false 与缺的那条都不改写")
    void passesViewThrough() {
        StockSchemaCheck schemaCheck = mock(StockSchemaCheck.class);
        StockSchemaView view = new StockSchemaView(false, List.of(
                new StockSchemaView.Checked("stock_tbl", "chk_stock_count", false,
                        "ALTER TABLE stock_tbl ADD CONSTRAINT chk_stock_count CHECK (count >= 0);")),
                LocalDateTime.of(2026, 12, 24, 16, 40, 11));
        when(schemaCheck.check()).thenReturn(view);

        Result result = new StockSchemaController(schemaCheck).schema();

        assertEquals(Result.SUCCESS_CODE, result.getCode());
        assertSame(view, result.getData());
        assertFalse(((StockSchemaView) result.getData()).allPresent());
        verify(schemaCheck).check();
    }

    @Test
    @DisplayName("查不动：503 原样抛，不回一份「都在」的空结论")
    void propagatesUnavailable() {
        StockSchemaCheck schemaCheck = mock(StockSchemaCheck.class);
        ApiException error = new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "查不到库存约束");
        when(schemaCheck.check()).thenThrow(error);

        ApiException thrown = assertThrows(ApiException.class, () -> new StockSchemaController(schemaCheck).schema());
        assertSame(error, thrown);
    }
}
