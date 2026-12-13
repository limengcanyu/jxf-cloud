package com.spring.cloud.alert.service.receipt;

/**
 * 回执相关的业务错误：controller 直接拿 {@link #code()} 填 {@code Result.code}，
 * 不用异常处理器（本服务没引 athena-common-web）。
 */
public class AlertReceiptException extends RuntimeException {

    private final String code;

    public AlertReceiptException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
