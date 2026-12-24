package com.spring.cloud.stock.service.service.impl;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.stock.service.dto.StockDeductRequest;
import com.spring.cloud.stock.service.dto.StockDeductResult;
import com.spring.cloud.stock.service.entity.StockDeduct;
import com.spring.cloud.stock.service.entity.StockLedger;
import com.spring.cloud.stock.service.mapper.StockAdjustMapper;
import com.spring.cloud.stock.service.mapper.StockDeductMapper;
import com.spring.cloud.stock.service.mapper.StockLedgerMapper;
import com.spring.cloud.stock.service.mapper.StockMapper;
import com.spring.cloud.stock.service.metrics.StockDeductAppliedMetrics;
import com.spring.cloud.stock.service.metrics.StockDeductRejectionMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;

import java.lang.reflect.Field;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 拒绝原因的分支归属：每个失败点在抛出前记且只记自己的 reason。
 *
 * <p>这些分支在集成测试里也能覆盖，但那边只能看到 HTTP 状态码；状态码 400 对应四个不同 reason，
 * 只有单元测试能把「是 deductNo 错了还是 count 错了」钉死。</p>
 */
@ExtendWith(MockitoExtension.class)
class StockServiceImplTest {

    @Mock
    private StockMapper stockMapper;

    @Mock
    private StockDeductMapper stockDeductMapper;

    /**
     * 扣减成功后要记账，不注入就是 NPE——单测只关心「记账被调到了」，内容由真库测试验。
     */
    @Mock
    private StockLedgerMapper stockLedgerMapper;

    /**
     * 第 42 件加了调整：构造参数多一个 mapper，不声明出来 Mockito 会把扣减那几个 mock 全传 null。
     */
    @Mock
    private StockAdjustMapper stockAdjustMapper;

    @Mock
    private StockDeductRejectionMetrics rejectionMetrics;

    @Mock
    private StockDeductAppliedMetrics appliedMetrics;

    /**
     * 第 42 件给实现类加了构造函数（{@code TransactionTemplate} 要拿事务管理器建），
     * Mockito 就不再走字段注入了，这里显式 new + 反射塞依赖，和 {@code PointAdjustServiceTest} 一个路子。
     */
    @Mock
    private PlatformTransactionManager transactionManager;

    private StockServiceImpl stockService;

    @BeforeEach
    void setUp() {
        stockService = new StockServiceImpl(transactionManager);
        inject("stockMapper", stockMapper);
        inject("stockDeductMapper", stockDeductMapper);
        inject("stockLedgerMapper", stockLedgerMapper);
        inject("stockAdjustMapper", stockAdjustMapper);
        inject("rejectionMetrics", rejectionMetrics);
        inject("appliedMetrics", appliedMetrics);
    }

    private void inject(String field, Object value) {
        try {
            Field target = StockServiceImpl.class.getDeclaredField(field);
            target.setAccessible(true);
            target.set(stockService, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("字段塞不进去: " + field, e);
        }
    }

    @Test
    @DisplayName("请求体为空记 invalid-body")
    void rejectsNullBody() {
        ApiException e = assertThrows(ApiException.class, () -> stockService.deduct(null));

        assertEquals(HttpStatus.BAD_REQUEST, e.getStatus());
        verify(rejectionMetrics).record(StockDeductRejectionMetrics.INVALID_BODY);
        verify(appliedMetrics, never()).record(anyString());
        verify(stockDeductMapper, never()).insert(any(StockDeduct.class));
    }

    @Test
    @DisplayName("deductNo 空白与超长都记 invalid-deduct-no，不混进 commodityCode")
    void rejectsBadDeductNo() {
        assertRejected(StockDeductRejectionMetrics.INVALID_DEDUCT_NO,
                new StockDeductRequest("  ", "product-1", 1));
        assertRejected(StockDeductRejectionMetrics.INVALID_DEDUCT_NO,
                new StockDeductRequest("D".repeat(65), "product-1", 1));

        verify(rejectionMetrics, times(2)).record(StockDeductRejectionMetrics.INVALID_DEDUCT_NO);
    }

    @Test
    @DisplayName("commodityCode 空白记 invalid-commodity-code")
    void rejectsBadCommodityCode() {
        assertRejected(StockDeductRejectionMetrics.INVALID_COMMODITY_CODE,
                new StockDeductRequest("D0001", "", 1));

        verify(rejectionMetrics).record(StockDeductRejectionMetrics.INVALID_COMMODITY_CODE);
    }

    @Test
    @DisplayName("count 为 null、0、超上限都记 invalid-count")
    void rejectsBadCount() {
        assertRejected(StockDeductRejectionMetrics.INVALID_COUNT, new StockDeductRequest("D0001", "product-1", null));
        assertRejected(StockDeductRejectionMetrics.INVALID_COUNT, new StockDeductRequest("D0001", "product-1", 0));
        assertRejected(StockDeductRejectionMetrics.INVALID_COUNT,
                new StockDeductRequest("D0001", "product-1", 1_000_001));

        verify(rejectionMetrics, times(3)).record(StockDeductRejectionMetrics.INVALID_COUNT);
    }

    @Test
    @DisplayName("条件更新 0 行且查不到库存记 not-found（404），不是 insufficient")
    void rejectsMissingCommodity() {
        when(stockDeductMapper.insert(any(StockDeduct.class))).thenReturn(1);
        when(stockMapper.deduct("product-9", 1)).thenReturn(0);
        when(stockMapper.selectCountByCommodityCode("product-9")).thenReturn(null);

        ApiException e = assertThrows(ApiException.class,
                () -> stockService.deduct(new StockDeductRequest("D0001", "product-9", 1)));

        assertEquals(HttpStatus.NOT_FOUND, e.getStatus());
        verify(rejectionMetrics).record(StockDeductRejectionMetrics.NOT_FOUND);
        verify(rejectionMetrics, never()).record(StockDeductRejectionMetrics.INSUFFICIENT);
    }

    @Test
    @DisplayName("商品存在但不够扣记 insufficient（409），文案带当前库存")
    void rejectsInsufficientStock() {
        when(stockDeductMapper.insert(any(StockDeduct.class))).thenReturn(1);
        when(stockMapper.deduct("product-1", 5)).thenReturn(0);
        when(stockMapper.selectCountByCommodityCode("product-1")).thenReturn(2);

        ApiException e = assertThrows(ApiException.class,
                () -> stockService.deduct(new StockDeductRequest("D0001", "product-1", 5)));

        assertEquals(HttpStatus.CONFLICT, e.getStatus());
        assertTrue(e.getMessage().contains("当前 2"));
        verify(rejectionMetrics).record(StockDeductRejectionMetrics.INSUFFICIENT);
        verify(rejectionMetrics, never()).record(StockDeductRejectionMetrics.NOT_FOUND);
    }

    @Test
    @DisplayName("幂等命中是成功响应，一次都不记")
    void replayDoesNotCount() {
        when(stockDeductMapper.insert(any(StockDeduct.class))).thenThrow(new DuplicateKeyException("uk_deduct_no"));
        when(stockDeductMapper.selectOne(any())).thenReturn(new StockDeduct()
                .setDeductNo("D0001").setCommodityCode("product-1").setCount(2));
        when(stockMapper.selectCountByCommodityCode("product-1")).thenReturn(8);

        StockDeductResult result = stockService.deduct(new StockDeductRequest("D0001", "product-1", 2));

        assertFalse(result.applied());
        assertEquals(8, result.remaining());
        verify(rejectionMetrics, never()).record(anyString());
        verify(appliedMetrics).record(StockDeductAppliedMetrics.SKIPPED);
        verify(appliedMetrics, never()).record(StockDeductAppliedMetrics.APPLIED);
        verify(stockMapper, never()).deduct(anyString(), anyInt());
    }

    @Test
    @DisplayName("同一个 deductNo 换了商品或数量：409 deduct-no-reused，不返回上次那条，也不记 applied")
    void rejectsReusedDeductNo() {
        when(stockDeductMapper.insert(any(StockDeduct.class))).thenThrow(new DuplicateKeyException("uk_deduct_no"));
        when(stockDeductMapper.selectOne(any())).thenReturn(new StockDeduct()
                .setDeductNo("D0001").setCommodityCode("product-1").setCount(2));

        for (StockDeductRequest request : List.of(
                new StockDeductRequest("D0001", "product-3", 2),
                new StockDeductRequest("D0001", "product-1", 3))) {
            ApiException exception = assertThrows(ApiException.class, () -> stockService.deduct(request),
                    "换了参数就不该当作「之前扣过了」：" + request);
            assertEquals(409, exception.getStatus().value());
            assertTrue(exception.getMessage().contains("同一个 deductNo"), exception.getMessage());
        }

        verify(rejectionMetrics, times(2)).record(StockDeductRejectionMetrics.DEDUCT_NO_REUSED);
        verify(rejectionMetrics, never()).record(StockDeductRejectionMetrics.INSUFFICIENT);
        verify(appliedMetrics, never()).record(anyString());
        verify(stockMapper, never()).deduct(anyString(), anyInt());
    }

    @Test
    @DisplayName("扣减成功不计数")
    void successDoesNotCount() {
        when(stockDeductMapper.insert(any(StockDeduct.class))).thenReturn(1);
        when(stockMapper.deduct("product-1", 3)).thenReturn(1);
        when(stockMapper.selectCountByCommodityCode("product-1")).thenReturn(7);

        StockDeductResult result = stockService.deduct(new StockDeductRequest("D0001", "product-1", 3));

        assertTrue(result.applied());
        assertEquals(7, result.remaining());
        verify(rejectionMetrics, never()).record(anyString());
        verify(appliedMetrics).record(StockDeductAppliedMetrics.APPLIED);
        verify(appliedMetrics, never()).record(StockDeductAppliedMetrics.SKIPPED);
    }

    @Test
    @DisplayName("扣减成功写一行出库账：负 delta、快照取扣完的余额、ref_no 用 deductNo")
    void recordsLedgerOnSuccess() {
        when(stockDeductMapper.insert(any(StockDeduct.class))).thenReturn(1);
        when(stockMapper.deduct("product-1", 30)).thenReturn(1);
        when(stockMapper.selectCountByCommodityCode("product-1")).thenReturn(70);

        stockService.deduct(new StockDeductRequest("L0001", "product-1", 30));

        ArgumentCaptor<StockLedger> captor = ArgumentCaptor.forClass(StockLedger.class);
        verify(stockLedgerMapper).insert(captor.capture());
        StockLedger ledger = captor.getValue();
        assertEquals(StockLedger.OUT, ledger.getKind());
        assertEquals(-30, ledger.getDelta());
        assertEquals(70, ledger.getBalanceAfter(), "快照必须是扣完之后的余额");
        assertEquals("L0001", ledger.getRefNo());
        assertEquals("product-1", ledger.getCommodityCode());
    }

    @Test
    @DisplayName("库存不足不记账：409 会回滚，账本不能留孤儿行")
    void doesNotRecordLedgerWhenInsufficient() {
        when(stockDeductMapper.insert(any(StockDeduct.class))).thenReturn(1);
        when(stockMapper.deduct("product-1", 9)).thenReturn(0);
        when(stockMapper.selectCountByCommodityCode("product-1")).thenReturn(4);

        assertThrows(ApiException.class,
                () -> stockService.deduct(new StockDeductRequest("L0002", "product-1", 9)));

        verify(stockLedgerMapper, never()).insert(any(StockLedger.class));
    }

    private void assertRejected(String reason, StockDeductRequest request) {
        assertThrows(ApiException.class, () -> stockService.deduct(request));
        verify(rejectionMetrics, atLeastOnce()).record(reason);
    }
}
