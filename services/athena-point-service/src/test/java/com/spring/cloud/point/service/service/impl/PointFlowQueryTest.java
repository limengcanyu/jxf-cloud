package com.spring.cloud.point.service.service.impl;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.point.service.credit.PointCreditRepository;
import com.spring.cloud.point.service.dto.PointFlowSummary;
import com.spring.cloud.point.service.dto.PointFlowView;
import com.spring.cloud.point.service.mapper.PointMapper;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 参数校验必须在 service 层就能测到：controller 只是转发，真正的边界在这里。
 */
@ExtendWith(MockitoExtension.class)
class PointFlowQueryTest {

    @Mock
    private PointCreditRepository pointCreditRepository;

    @Mock
    private PointMapper pointMapper;

    @InjectMocks
    private PointServiceImpl pointService;

    @Test
    @DisplayName("pointCode 空或空白直接 400")
    void rejectsBlankPointCode() {
        assertBadRequest(() -> pointService.flows(null, null));
        assertBadRequest(() -> pointService.flows("   ", null));
        verify(pointCreditRepository, never()).recentFlows(anyString(), anyInt());
    }

    @Test
    @DisplayName("pointCode 超长（与字段长度不一致）直接 400")
    void rejectsTooLongPointCode() {
        assertBadRequest(() -> pointService.flows("x".repeat(65), null));
    }

    @Test
    @DisplayName("limit 越界直接 400，不静默截断")
    void rejectsOutOfRangeLimit() {
        assertBadRequest(() -> pointService.flows("U1", 0));
        assertBadRequest(() -> pointService.flows("U1", -1));
        assertBadRequest(() -> pointService.flows("U1", 101));
        verify(pointCreditRepository, never()).recentFlows(anyString(), anyInt());
    }

    @Test
    @DisplayName("不传 limit 用默认 20")
    void usesDefaultLimit() {
        when(pointCreditRepository.balance("U1")).thenReturn(0);
        when(pointCreditRepository.recentFlows("U1", 20)).thenReturn(List.of());

        PointFlowSummary summary = pointService.flows("U1", null);

        assertEquals("U1", summary.pointCode());
        assertEquals(0, summary.balance());
        verify(pointCreditRepository).recentFlows("U1", 20);
    }

    @Test
    @DisplayName("边界值 1 与 100 放行，pointCode 会去空白")
    void acceptsBoundaryLimit() {
        when(pointCreditRepository.balance("U1")).thenReturn(7);
        when(pointCreditRepository.recentFlows("U1", 1))
                .thenReturn(List.of(new PointFlowView("m-1", 7, 1, "2026-12-10 09:00:00.000")));
        when(pointCreditRepository.recentFlows("U1", 100)).thenReturn(List.of());

        assertEquals(1, pointService.flows(" U1 ", 1).flows().size());
        assertEquals(7, pointService.flows("U1", 100).balance());
    }

    private static void assertBadRequest(Runnable call) {
        ApiException exception = assertThrows(ApiException.class, call::run);
        assertEquals(HttpStatus.BAD_REQUEST, exception.getStatus());
    }
}
