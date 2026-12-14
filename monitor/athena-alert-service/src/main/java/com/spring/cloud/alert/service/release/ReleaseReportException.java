package com.spring.cloud.alert.service.release;

/**
 * 发布记录的参数错误 / 查不到；code 进 {@code Result.code}，HTTP 状态保持 200。
 */
public class ReleaseReportException extends RuntimeException {

    private final String code;

    public ReleaseReportException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
