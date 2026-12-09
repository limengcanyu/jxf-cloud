package com.spring.cloud.common.exception;

import org.springframework.http.HttpStatus;

/**
 * 权限不足。由全局异常处理返回 403。
 */
public class PermissionException extends ApiException {

    public PermissionException(String message) {
        super(HttpStatus.FORBIDDEN, message);
    }
}
