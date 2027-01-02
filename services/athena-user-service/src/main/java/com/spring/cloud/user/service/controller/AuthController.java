package com.spring.cloud.user.service.controller;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.user.service.dto.LoginRequest;
import com.spring.cloud.user.service.service.LoginService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 登录入口，失败时由全局异常处理返回 401，供前端跳转登录页。
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/user")
public class AuthController {

    private final LoginService loginService;

    /**
     * 登录并签发 token。网关侧对应的访问路径为 /user/login。
     */
    @PostMapping("/login")
    public Result login(@RequestBody LoginRequest request) {
        return Result.builder()
                .code(Result.SUCCESS_CODE)
                .message("ok")
                .data(loginService.login(request))
                .build();
    }
}
