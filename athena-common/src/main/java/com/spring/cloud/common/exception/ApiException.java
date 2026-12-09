package com.spring.cloud.common.exception;

import lombok.Getter;
import org.springframework.http.HttpStatus;

/**
 * 业务异常基类：携带 HTTP 状态码与业务码，由全局异常处理统一转换。
 */
@Getter
public class ApiException extends RuntimeException {

    private final HttpStatus status;

    private final String code;

    public ApiException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public ApiException(HttpStatus status, String message) {
        this(status, String.valueOf(status.value()), message);
    }
}
