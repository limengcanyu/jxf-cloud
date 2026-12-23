package com.spring.cloud.point.service.adjust;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.point.service.conflict.PointConflictMetrics;
import com.spring.cloud.point.service.conflict.PointIdempotencyConflictRecorder;
import com.spring.cloud.point.service.conflict.PointIdempotencyConflictRepository;
import com.spring.cloud.point.service.dto.PointAdjustSummary;
import com.spring.cloud.point.service.dto.PointAdjustView;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import com.spring.cloud.point.service.lot.PointLotProperties;
import com.spring.cloud.point.service.lot.PointLotRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 查询参数校验与 hasMore 判定，不启容器。
 */
class PointAdjustQueryTest {

    private PointAdjustRepository repository;

    private PointAdjustService service;

    @BeforeEach
    void setUp() {
        repository = mock(PointAdjustRepository.class);
        PointLotProperties properties = new PointLotProperties();
        properties.setTtl(java.time.Duration.ofDays(365));
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        service = new PointAdjustService(repository, mock(PointLotRepository.class), properties,
                transactionManager, conflictRecorder(transactionManager), new SimpleMeterRegistry());
    }

    private static PointIdempotencyConflictRecorder conflictRecorder(PlatformTransactionManager manager) {
        return new PointIdempotencyConflictRecorder(
                mock(PointIdempotencyConflictRepository.class), manager,
                new PointConflictMetrics(new SimpleMeterRegistry()));
    }

    @Test
    @DisplayName("pointCode 为空或超长都是 400")
    void validatesPointCode() {
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.adjusts(null, null, null)).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.adjusts("  ", null, null)).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.adjusts("x".repeat(65), null, null)).getStatus());
    }

    @Test
    @DisplayName("limit 与 beforeId 越界都是 400")
    void validatesLimitAndCursor() {
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.adjusts("U-1", 0, null)).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.adjusts("U-1", 101, null)).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.adjusts("U-1", null, 0L)).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.adjusts("U-1", null, -5L)).getStatus());
    }

    @Test
    @DisplayName("默认取 20 条，多查一条说明还有下一页")
    void defaultsToTwentyAndDetectsMore() {
        when(repository.recentAdjusts(eq("U-1"), any(), eq(21))).thenReturn(views(21));

        PointAdjustSummary summary = service.adjusts("U-1", null, null);

        assertEquals(20, summary.adjusts().size());
        assertTrue(summary.hasMore());
        verify(repository).recentAdjusts("U-1", null, 21);
    }

    @Test
    @DisplayName("记录不足一页时 hasMore 为假")
    void noMoreWhenFewerRows() {
        when(repository.recentAdjusts("U-1", null, 21)).thenReturn(views(3));

        PointAdjustSummary summary = service.adjusts("U-1", null, null);

        assertEquals(3, summary.adjusts().size());
        assertFalse(summary.hasMore());
    }

    @Test
    @DisplayName("带游标时把 beforeId 原样传给仓储")
    void passesCursorThrough() {
        when(repository.recentAdjusts("U-1", 99L, 6)).thenReturn(views(2));

        PointAdjustSummary summary = service.adjusts("U-1", 5, 99L);

        assertEquals(2, summary.adjusts().size());
        assertFalse(summary.hasMore());
        verify(repository).recentAdjusts("U-1", 99L, 6);
    }

    private static List<PointAdjustView> views(int count) {
        List<PointAdjustView> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(new PointAdjustView(1000L - i, "A-" + i, 1, 0, 1, "r", "rock",
                    "2026-12-11 10:00:00.000"));
        }
        return rows;
    }
}
