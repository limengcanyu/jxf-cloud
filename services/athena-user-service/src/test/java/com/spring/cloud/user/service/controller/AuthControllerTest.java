package com.spring.cloud.user.service.controller;

import com.spring.cloud.common.advice.ResponseControllerAdvice;
import com.spring.cloud.common.dto.Result;
import com.spring.cloud.user.service.dto.LoginResponse;
import com.spring.cloud.user.service.exception.LoginFailedException;
import com.spring.cloud.user.service.service.LoginService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class AuthControllerTest {

    @Mock
    private LoginService loginService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new AuthController(loginService))
                .setControllerAdvice(new ResponseControllerAdvice())
                .build();
    }

    @Test
    @DisplayName("登录成功返回 200 与 token")
    void loginSuccess() throws Exception {
        when(loginService.login(any())).thenReturn(LoginResponse.builder()
                .token("jwt-token")
                .userId("U000001")
                .build());

        mockMvc.perform(post("/user/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"123456\"}"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(Result.SUCCESS_CODE)))
                .andExpect(content().string(containsString("jwt-token")));
    }

    @Test
    @DisplayName("登录失败由全局异常处理返回 401")
    void loginFailed() throws Exception {
        when(loginService.login(any())).thenThrow(new LoginFailedException("用户名或密码错误"));

        mockMvc.perform(post("/user/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"wrong\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string(containsString("\"code\":\"401\"")))
                .andExpect(content().string(containsString("用户名或密码错误")));
    }
}
