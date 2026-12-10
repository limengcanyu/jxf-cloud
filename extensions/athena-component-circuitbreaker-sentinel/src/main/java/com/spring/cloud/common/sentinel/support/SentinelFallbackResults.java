package com.spring.cloud.common.sentinel.support;

import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.spring.cloud.common.dto.Result;

import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;

/**
 * Sentinel 侧降级响应归一，规则与 resilience4j 组件保持一致：熔断 503、超时 504。
 */
public final class SentinelFallbackResults {

    public static final String CODE_UNAVAILABLE = "503";

    public static final String CODE_TIMEOUT = "504";

    private SentinelFallbackResults() {
    }

    public static Result of(Throwable cause) {
        if (cause instanceof BlockException) {
            return build(CODE_UNAVAILABLE, "下游服务已熔断，请稍后重试");
        }
        if (isTimeout(cause)) {
            return build(CODE_TIMEOUT, "下游服务响应超时，请稍后重试");
        }
        return build(CODE_UNAVAILABLE, "下游服务暂不可用，请稍后重试");
    }

    private static Result build(String code, String message) {
        return Result.builder().code(code).message(message).build();
    }

    private static boolean isTimeout(Throwable cause) {
        Throwable current = cause;
        while (current != null) {
            if (current instanceof TimeoutException || current instanceof SocketTimeoutException) {
                return true;
            }
            if (current.getCause() == current) {
                return false;
            }
            current = current.getCause();
        }
        return false;
    }
}
