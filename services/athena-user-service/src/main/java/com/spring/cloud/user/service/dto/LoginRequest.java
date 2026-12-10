package com.spring.cloud.user.service.dto;

import lombok.Data;

@Data
public class LoginRequest {

    private String username;

    private String password;

    /**
     * 可选，多租户下用于限定账号归属；不传则按用户名全局匹配。
     */
    private String tenantId;
}
