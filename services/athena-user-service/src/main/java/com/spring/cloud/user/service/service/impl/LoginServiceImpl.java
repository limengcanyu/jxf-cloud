package com.spring.cloud.user.service.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.spring.cloud.common.constant.JwtConst;
import com.spring.cloud.common.entity.TokenEntity;
import com.spring.cloud.user.service.dto.LoginRequest;
import com.spring.cloud.user.service.dto.LoginResponse;
import com.spring.cloud.user.service.entity.UserAccount;
import com.spring.cloud.user.service.exception.LoginFailedException;
import com.spring.cloud.user.service.mapper.UserAccountMapper;
import com.spring.cloud.user.service.service.LoginService;
import com.spring.cloud.user.service.service.TokenIssuer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.UUID;

/**
 * 登录实现：查账号、校验口令与状态、签发 token。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LoginServiceImpl implements LoginService {

    private static final int STATUS_ENABLED = 1;

    private final UserAccountMapper userAccountMapper;

    private final PasswordEncoder passwordEncoder;

    private final TokenIssuer tokenIssuer;

    @Override
    public LoginResponse login(LoginRequest request) {
        String username = request.getUsername() == null ? "" : request.getUsername().trim();
        String password = request.getPassword();
        if (!StringUtils.hasText(username) || !StringUtils.hasText(password)) {
            throw new LoginFailedException("用户名和密码不能为空");
        }

        UserAccount account = userAccountMapper.selectOne(Wrappers.<UserAccount>lambdaQuery()
                .eq(UserAccount::getUsername, username)
                .eq(StringUtils.hasText(request.getTenantId()), UserAccount::getTenantId, request.getTenantId()));

        if (account == null
                || account.getStatus() == null
                || account.getStatus() != STATUS_ENABLED
                || !passwordEncoder.matches(password, account.getPassword())) {
            log.info("登录失败，username: {}", username);
            throw new LoginFailedException("用户名或密码错误");
        }

        String loginUUID = UUID.randomUUID().toString().replace("-", "");
        TokenEntity tokenEntity = TokenEntity.builder()
                .tenantId(account.getTenantId())
                .companyId(account.getCompanyId())
                .userId(account.getUserId())
                .loginUUID(loginUUID)
                .build();

        return LoginResponse.builder()
                .token(tokenIssuer.issue(tokenEntity))
                .tenantId(account.getTenantId())
                .companyId(account.getCompanyId())
                .userId(account.getUserId())
                .username(account.getUsername())
                .expireAt(System.currentTimeMillis() + JwtConst.JWT_TTL)
                .build();
    }
}
