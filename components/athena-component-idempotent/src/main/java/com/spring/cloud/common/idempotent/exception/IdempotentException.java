package com.spring.cloud.common.idempotent.exception;

import com.spring.cloud.common.exception.ApiException;
import org.springframework.http.HttpStatus;

/**
 * 幂等冲突：409，业务码与 HTTP 状态码保持一致，前端按 code 判断即可。
 */
public class IdempotentException extends ApiException {

    public static final String CODE = "409";

    public IdempotentException(String message) {
        super(HttpStatus.CONFLICT, CODE, message);
    }
}
