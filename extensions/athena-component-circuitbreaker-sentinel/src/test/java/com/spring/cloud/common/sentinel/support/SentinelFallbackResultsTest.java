package com.spring.cloud.common.sentinel.support;

import com.alibaba.csp.sentinel.slots.block.degrade.DegradeException;
import com.spring.cloud.common.dto.Result;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sentinel 降级响应归一：与 resilience4j 组件保持同一套错误码。
 */
class SentinelFallbackResultsTest {

    @Test
    @DisplayName("BlockException 映射为 503 熔断文案")
    void blockExceptionMapsTo503() {
        Result result = SentinelFallbackResults.of(new DegradeException("athena-stock-service"));

        assertThat(result.getCode()).isEqualTo("503");
        assertThat(result.getMessage()).isEqualTo("下游服务已熔断，请稍后重试");
    }

    @Test
    @DisplayName("超时映射为 504")
    void timeoutMapsTo504() {
        assertThat(SentinelFallbackResults.of(new TimeoutException("timeout")).getCode()).isEqualTo("504");
    }

    @Test
    @DisplayName("嵌套的 SocketTimeoutException 也能识别为超时")
    void nestedSocketTimeoutMapsTo504() {
        Result result = SentinelFallbackResults.of(new RuntimeException("wrapper",
                new SocketTimeoutException("read timed out")));

        assertThat(result.getCode()).isEqualTo("504");
    }

    @Test
    @DisplayName("其它异常映射为 503 且不泄露原始信息")
    void otherErrorsMapTo503() {
        Result result = SentinelFallbackResults.of(new IllegalStateException("内部连接串"));

        assertThat(result.getCode()).isEqualTo("503");
        assertThat(result.getMessage()).isEqualTo("下游服务暂不可用，请稍后重试");
    }
}
