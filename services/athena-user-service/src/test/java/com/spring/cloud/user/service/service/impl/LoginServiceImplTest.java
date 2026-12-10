package com.spring.cloud.user.service.service.impl;

import com.spring.cloud.common.entity.TokenEntity;
import com.spring.cloud.user.service.dto.LoginRequest;
import com.spring.cloud.user.service.dto.LoginResponse;
import com.spring.cloud.user.service.entity.UserAccount;
import com.spring.cloud.user.service.exception.LoginFailedException;
import com.spring.cloud.user.service.mapper.UserAccountMapper;
import com.spring.cloud.user.service.service.TokenIssuer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class LoginServiceImplTest {

    @Mock
    private UserAccountMapper userAccountMapper;

    @Mock
    private TokenIssuer tokenIssuer;

    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    private LoginServiceImpl loginService;

    @BeforeEach
    void setUp() {
        loginService = new LoginServiceImpl(userAccountMapper, passwordEncoder, tokenIssuer);
    }

    private static LoginRequest request(String username, String password) {
        LoginRequest request = new LoginRequest();
        request.setUsername(username);
        request.setPassword(password);
        return request;
    }

    private UserAccount account(String rawPassword, int status) {
        UserAccount account = new UserAccount();
        account.setTenantId("T000001");
        account.setCompanyId("C000001");
        account.setUserId("U000001");
        account.setUsername("admin");
        account.setPassword(passwordEncoder.encode(rawPassword));
        account.setStatus(status);
        return account;
    }

    @Test
    @DisplayName("登录成功：签发 token 并返回身份信息")
    void loginSuccess() {
        when(userAccountMapper.selectOne(any())).thenReturn(account("123456", 1));
        when(tokenIssuer.issue(any())).thenReturn("jwt-token");

        LoginResponse response = loginService.login(request("admin", "123456"));

        assertEquals("jwt-token", response.getToken());
        assertEquals("T000001", response.getTenantId());
        assertEquals("C000001", response.getCompanyId());
        assertEquals("U000001", response.getUserId());
        assertTrue(response.getExpireAt() > System.currentTimeMillis());

        ArgumentCaptor<TokenEntity> captor = ArgumentCaptor.forClass(TokenEntity.class);
        verify(tokenIssuer).issue(captor.capture());
        assertEquals("U000001", captor.getValue().getUserId());
        assertEquals("T000001", captor.getValue().getTenantId());
        assertEquals(32, captor.getValue().getLoginUUID().length());
    }

    @Test
    @DisplayName("口令错误：抛登录失败且不签发 token")
    void wrongPassword() {
        when(userAccountMapper.selectOne(any())).thenReturn(account("123456", 1));

        assertThrows(LoginFailedException.class, () -> loginService.login(request("admin", "wrong")));
        verify(tokenIssuer, never()).issue(any());
    }

    @Test
    @DisplayName("账号不存在：抛登录失败")
    void userNotFound() {
        when(userAccountMapper.selectOne(any())).thenReturn(null);

        assertThrows(LoginFailedException.class, () -> loginService.login(request("admin", "123456")));
        verify(tokenIssuer, never()).issue(any());
    }

    @Test
    @DisplayName("账号被禁用：抛登录失败")
    void disabledUser() {
        when(userAccountMapper.selectOne(any())).thenReturn(account("123456", 0));

        assertThrows(LoginFailedException.class, () -> loginService.login(request("admin", "123456")));
        verify(tokenIssuer, never()).issue(any());
    }

    @Test
    @DisplayName("用户名或口令为空：直接拒绝，不查库")
    void blankCredentials() {
        assertThrows(LoginFailedException.class, () -> loginService.login(request("", "123456")));
        assertThrows(LoginFailedException.class, () -> loginService.login(request("admin", " ")));

        verify(userAccountMapper, never()).selectOne(any());
    }
}
