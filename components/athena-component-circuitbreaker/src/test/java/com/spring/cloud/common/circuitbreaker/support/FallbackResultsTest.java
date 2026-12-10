package com.spring.cloud.common.circuitbreaker.support;

import com.spring.cloud.common.dto.Result;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 降级响应归一：错误码必须与 HTTP 语义一致，熔断 503、超时 504。
 */
class FallbackResultsTest {

    @Test
    @DisplayName("熔断打开时返回 503 与熔断文案")
    void circuitOpenMapsTo503() {
        CallNotPermittedException cause = CallNotPermittedException.createCallNotPermittedException(
                CircuitBreaker.ofDefaults("stub"));

        Result result = FallbackResults.of(cause);

        assertThat(result.getCode()).isEqualTo("503");
        assertThat(result.getMessage()).isEqualTo("下游服务已熔断，请稍后重试");
    }

    @Test
    @DisplayName("超时返回 504")
    void timeoutMapsTo504() {
        Result result = FallbackResults.of(new TimeoutException("timeout"));

        assertThat(result.getCode()).isEqualTo("504");
        assertThat(result.getMessage()).isEqualTo("下游服务响应超时，请稍后重试");
    }

    @Test
    @DisplayName("超时藏在异常链里也能识别")
    void nestedSocketTimeoutMapsTo504() {
        Result result = FallbackResults.of(new RuntimeException("feign 包装",
                new RuntimeException("socket", new SocketTimeoutException("read timed out"))));

        assertThat(result.getCode()).isEqualTo("504");
    }

    @Test
    @DisplayName("普通异常返回 503，且不泄露原始异常信息")
    void otherErrorsMapTo503() {
        Result result = FallbackResults.of(new IllegalStateException("数据库密码错误"));

        assertThat(result.getCode()).isEqualTo("503");
        assertThat(result.getMessage()).isEqualTo("下游服务暂不可用，请稍后重试");
    }
}
