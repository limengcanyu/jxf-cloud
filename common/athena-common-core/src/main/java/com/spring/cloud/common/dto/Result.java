package com.spring.cloud.common.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 统一响应体：code 为业务码，成功固定为 {@link #SUCCESS_CODE}。
 */
@Builder
@Data
@NoArgsConstructor
@AllArgsConstructor
public class Result {

    public static final String SUCCESS_CODE = "0";

    private String code;

    private String message;

    private Object data;
}
