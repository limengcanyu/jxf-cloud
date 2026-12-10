package com.spring.cloud.user.service.service;

import com.spring.cloud.user.service.dto.LoginRequest;
import com.spring.cloud.user.service.dto.LoginResponse;

/**
 * 账号登录，成功返回 token 与身份信息。
 */
public interface LoginService {

    LoginResponse login(LoginRequest request);
}
