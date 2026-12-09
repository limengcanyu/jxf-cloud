package com.spring.cloud.common.exception;

/**
 * 未分类的业务异常，由全局异常处理返回 500。
 */
public class MyException extends RuntimeException {

    public MyException(String message) {
        super(message);
    }

    public MyException(String message, Throwable cause) {
        super(message, cause);
    }
}
