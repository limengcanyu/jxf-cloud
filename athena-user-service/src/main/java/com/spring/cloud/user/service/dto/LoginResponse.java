package com.spring.cloud.user.service.dto;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class LoginResponse {

    private String token;

    private String tenantId;

    private String companyId;

    private String userId;

    private String username;

    /**
     * token 过期时间（毫秒时间戳）。
     */
    private long expireAt;
}
