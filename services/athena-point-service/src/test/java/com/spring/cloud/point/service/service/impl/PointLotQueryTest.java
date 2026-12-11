package com.spring.cloud.point.service.service.impl;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.point.service.credit.PointCreditRepository;
import com.spring.cloud.point.service.dto.PointLotSummary;
import com.spring.cloud.point.service.dto.PointLotView;
import com.spring.cloud.point.service.lot.PointLotProperties;
import com.spring.cloud.point.service.lot.PointLotRepository;
import com.spring.cloud.point.service.lot.PointLotRepository.LotSnapshot;
import com.spring.cloud.point.service.mapper.PointMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 批次查询的参数校验与组装：校验在 service 层，格式化与过期标记也在这里定。
 */
@ExtendWith(MockitoExtension.class)
class PointLotQueryTest {

    @Mock
    private PointCreditRepository pointCreditRepository;

    @Mock
    private PointMapper pointMapper;

    @Mock
    private PointLotRepository pointLotRepository;

    @Mock
    private PointLotProperties pointLotProperties;

    @InjectMocks
    private PointServiceImpl pointService;

    @Test
    @DisplayName("pointCode 空或空白直接 400，不查库")
    void rejectsBlankPointCode() {
        assertBadRequest(() -> pointService.lots(null, null, null));
        assertBadRequest(() -> pointService.lots("   ", null, null));
        verify(pointLotRepository, never()).lots(anyString(), any(), anyBoolean(), anyInt());
    }

    @Test
    @DisplayName("pointCode 超长直接 400")
    void rejectsTooLongPointCode() {
        assertBadRequest(() -> pointService.lots("x".repeat(65), null, null));
    }

    @Test
    @DisplayName("limit 越界直接 400，不静默截断")
    void rejectsOutOfRangeLimit() {
        assertBadRequest(() -> pointService.lots("U1", 0, null));
        assertBadRequest(() -> pointService.lots("U1", -1, null));
        assertBadRequest(() -> pointService.lots("U1", 201, null));
        verify(pointLotRepository, never()).lots(anyString(), any(), anyBoolean(), anyInt());
    }

    @Test
    @DisplayName("不传 limit 用默认 50，不传 includeExpired 视为 false")
    void usesDefaults() {
        when(pointLotRepository.lots(eq("U1"), any(), eq(false), eq(50))).thenReturn(List.of());

        PointLotSummary summary = pointService.lots("U1", null, null);

        assertEquals("U1", summary.pointCode());
        assertTrue(summary.lots().isEmpty());
        verify(pointLotRepository).lots(eq("U1"), any(), eq(false), eq(50));
    }

    @Test
    @DisplayName("边界值 1 与 200 放行，pointCode 去空白，includeExpired 透传")
    void acceptsBoundaryValues() {
        when(pointLotRepository.lots(eq("U1"), any(), eq(true), eq(1))).thenReturn(List.of());
        when(pointLotRepository.lots(eq("U1"), any(), eq(true), eq(200))).thenReturn(List.of());

        pointService.lots(" U1 ", 1, true);
        pointService.lots(" U1 ", 200, true);

        verify(pointLotRepository).lots(eq("U1"), any(), eq(true), eq(1));
        verify(pointLotRepository).lots(eq("U1"), any(), eq(true), eq(200));
    }

    @Test
    @DisplayName("汇总字段与明细一起返回，时间格式化到毫秒")
    void mapsSummaryAndViews() {
        LocalDateTime created = LocalDateTime.of(2026, 1, 10, 12, 0, 0, 123_000_000);
        LocalDateTime future = created.plusDays(365);
        when(pointLotRepository.lots(eq("U1"), any(), eq(false), eq(50))).thenReturn(List.of(
                new LotSnapshot(2, "order-created:2", 30, 30, future, created),
                new LotSnapshot(1, "point-backfill:U1", 90, 40, null, created)));
        when(pointCreditRepository.balance("U1")).thenReturn(70);
        when(pointLotRepository.lotTotal("U1")).thenReturn(70);
        when(pointLotRepository.availableRemaining(eq("U1"), any())).thenReturn(70);
        when(pointLotRepository.availableLotCount(eq("U1"), any())).thenReturn(2);
        when(pointLotRepository.expiredRemaining(eq("U1"), any())).thenReturn(0);
        when(pointLotRepository.nextExpireAt(eq("U1"), any())).thenReturn(future);

        PointLotSummary summary = pointService.lots("U1", null, null);

        assertEquals(70, summary.balance());
        assertEquals(70, summary.lotTotal());
        assertEquals(70, summary.availableTotal());
        assertEquals(2, summary.availableLots());
        assertEquals(0, summary.expiredRemaining());
        assertEquals("2027-01-10 12:00:00.123", summary.nextExpireAt());

        List<PointLotView> lots = summary.lots();
        assertEquals(2, lots.size());
        assertEquals("order-created:2", lots.get(0).messageId());
        assertEquals(30, lots.get(0).count());
        assertEquals(30, lots.get(0).remaining());
        assertEquals("2027-01-10 12:00:00.123", lots.get(0).expireAt());
        assertEquals("2026-01-10 12:00:00.123", lots.get(0).createdAt());
        assertFalse(lots.get(0).expired());
        assertNull(lots.get(1).expireAt(), "永久批次没有到期时间");
        assertFalse(lots.get(1).expired());
    }

    @Test
    @DisplayName("已过期但仍有剩余的批次标记 expired=true，汇总里也算进 expiredRemaining")
    void marksExpiredLots() {
        LocalDateTime created = LocalDateTime.of(2026, 1, 1, 0, 0, 0);
        LocalDateTime past = LocalDateTime.now().minusDays(1);
        when(pointLotRepository.lots(eq("U1"), any(), eq(true), eq(50))).thenReturn(List.of(
                new LotSnapshot(3, "order-created:3", 10, 6, past, created)));
        when(pointCreditRepository.balance("U1")).thenReturn(6);
        when(pointLotRepository.lotTotal("U1")).thenReturn(6);
        when(pointLotRepository.availableRemaining(eq("U1"), any())).thenReturn(0);
        when(pointLotRepository.availableLotCount(eq("U1"), any())).thenReturn(0);
        when(pointLotRepository.expiredRemaining(eq("U1"), any())).thenReturn(6);
        when(pointLotRepository.nextExpireAt(eq("U1"), any())).thenReturn(null);

        PointLotSummary summary = pointService.lots("U1", null, true);

        assertTrue(summary.lots().get(0).expired());
        assertEquals(6, summary.expiredRemaining());
        assertEquals(0, summary.availableTotal());
        assertEquals(0, summary.availableLots());
        assertNull(summary.nextExpireAt());
    }

    private static void assertBadRequest(org.junit.jupiter.api.function.Executable executable) {
        ApiException exception = assertThrows(ApiException.class, executable);
        assertEquals(HttpStatus.BAD_REQUEST, exception.getStatus());
    }
}
