package com.spring.cloud.user.service.exception;

import com.spring.cloud.common.exception.ApiException;
import org.springframework.http.HttpStatus;

/**
 * 登录失败，返回 401。
 */
public class LoginFailedException extends ApiException {

    public LoginFailedException(String message) {
        super(HttpStatus.UNAUTHORIZED, message);
    }
}
