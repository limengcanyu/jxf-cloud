package com.spring.cloud.common.interceptor;

import com.spring.cloud.common.constant.TokenConst;
import com.spring.cloud.common.entity.User;
import com.spring.cloud.common.util.ThreadContextUtil;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 把网关写入的租户/用户信息放进线程上下文，供业务代码读取；请求结束后清理，避免线程复用串号。
 */
@Slf4j
@Component
public class SecurityInterceptor implements HandlerInterceptor {

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String tenantId = request.getHeader(TokenConst.TENANT_ID);
        String companyId = request.getHeader(TokenConst.COMPANY_ID);
        String userId = request.getHeader(TokenConst.USER_ID);
        String verifySignature = request.getHeader(TokenConst.VERIFY_SIGNATURE);
        log.debug("tenantId: {} companyId: {} userId: {} verifySignature: {}", tenantId, companyId, userId,
                verifySignature);

        ThreadContextUtil.setUser(User.builder()
                .tenantId(tenantId)
                .companyId(companyId)
                .userId(userId)
                .build());
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        ThreadContextUtil.clear();
    }
}
