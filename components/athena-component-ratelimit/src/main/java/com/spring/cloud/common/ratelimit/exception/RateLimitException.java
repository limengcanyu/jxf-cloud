package com.spring.cloud.common.ratelimit.exception;

import com.spring.cloud.common.exception.ApiException;
import org.springframework.http.HttpStatus;

/**
 * 触发限流：429，业务码与 HTTP 状态码保持一致。
 */
public class RateLimitException extends ApiException {

    public static final String CODE = "429";

    public RateLimitException(String message) {
        super(HttpStatus.TOO_MANY_REQUESTS, CODE, message);
    }
}
